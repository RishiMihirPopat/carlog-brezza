package com.carlog.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.carlog.app.CarLogApp
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.Locale
import kotlin.math.abs

enum class PaymentMatchConfidence {
    MERCHANT_AND_STOP,
    MERCHANT_ONLY,
    STOP_WINDOW_ONLY,
}

data class ParsedFuelPayment(
    val amountInr: Double,
    val merchant: String?,
    val packageName: String,
    val timestampMs: Long,
    val confidence: PaymentMatchConfidence,
)

/**
 * Strictly local-only Indian UPI / bank SMS fuel payment parser (100% unit-testable on JVM).
 * Non-matching notifications are dropped immediately in memory and never stored.
 */
object UpiPaymentParser {
    val ALLOWED_PACKAGES = setOf(
        "com.google.android.apps.nbu.paisa.user", // Google Pay
        "com.phonepe.app",                        // PhonePe
        "net.one97.paytm",                        // Paytm
        "in.org.npci.upiapp",                     // BHIM
        "com.dreamplug.androidapp",               // CRED
        "in.amazon.mShop.android.shopping",       // Amazon Pay
        "com.google.android.apps.messaging",      // Google Messages (Bank SMS)
        "com.samsung.android.messaging",          // Samsung Messages (Bank SMS)
    )

    private val FUEL_KEYWORDS = listOf(
        "HPCL", "BPCL", "IOCL", "INDIAN OIL", "INDIANOIL", "BHARAT PETROLEUM",
        "HINDUSTAN PETROLEUM", "HP PETROL", "SHELL INDIA", "SHELL FUEL",
        "NAYARA", "JIO BP", "JIO-BP", "ESSAR", "PETROL", "DIESEL",
        "FILLING STATION", "FUEL STATION", "AUTO FUEL", "SERVICE STATION",
    )

    private val NON_FUEL_EXCLUSIONS = listOf(
        "SWIGGY", "ZOMATO", "BLINKIT", "ZEPTO", "INSTAMART", "BIGBASKET",
        "AMAZON", "FLIPKART", "UBER", "OLA", "RAPIDO", "NETFLIX", "SPOTIFY",
        "CREDITED", "RECEIVED", "REFUND", "CASHBACK", "OTP",
    )

    private val AMOUNT_RE = Regex("""(?:₹|RS\.?|INR)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)""", RegexOption.IGNORE_CASE)
    private val PAID_TO_RE = Regex("""(?:PAID\s+TO|TO|AT)\s+([A-Z0-9 &.\-/]{3,40})""", RegexOption.IGNORE_CASE)

    internal fun combineNotificationText(shortText: String?, bigText: String?): String {
        val s = shortText?.trim().orEmpty()
        val b = bigText?.trim().orEmpty()
        return when {
            b.isEmpty() -> s
            s.isEmpty() || b.contains(s, ignoreCase = true) -> b
            else -> "$s $b"
        }
    }

    fun parse(
        packageName: String,
        title: String,
        text: String,
        timestampMs: Long,
        lastEngineStopMs: Long,
        knownMerchants: Set<String> = emptySet(),
        stopWindowMs: Long = 10 * 60 * 1000L,
    ): ParsedFuelPayment? {
        if (packageName !in ALLOWED_PACKAGES) return null
        val combined = "$title $text".trim()
        if (combined.isBlank()) return null
        val upper = combined.uppercase(Locale.US)

        // Allow Amazon Pay sender label ("Amazon Pay") without self-excluding fuel payments,
        // while still rejecting Amazon shopping orders / payments to Amazon merchant.
        val upperForExclusion = upper.replace("AMAZON PAY", "")

        // Ignore credits, refunds, OTPs, and known non-fuel merchants
        if (NON_FUEL_EXCLUSIONS.any { upperForExclusion.contains(it) }) return null

        // Require outgoing payment/debit cue
        val isDebit = listOf("PAID", "DEBITED", "SENT", "SPENT", "PAYMENT OF", "TXN OF", "UPI").any { upper.contains(it) }
        if (!isDebit) return null

        val amtMatch = AMOUNT_RE.find(combined) ?: return null
        val amount = amtMatch.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
        // Brezza 48 L tank realistic fill-up spend window: ₹300 .. ₹6,000
        if (amount !in 300.0..6000.0) return null

        val extractedMerchant = PAID_TO_RE.find(combined)?.groupValues?.getOrNull(1)
            ?.trim()
            ?.substringBefore(" VIA ")
            ?.substringBefore(" ON ")
            ?.substringBefore(" REF ")
            ?.trim()
            ?.takeIf { it.length >= 3 }

        val matchesFuelKeyword = FUEL_KEYWORDS.any { upper.contains(it) } ||
            knownMerchants.any { km -> km.length >= 3 && upper.contains(km.uppercase(Locale.US)) }

        // Only match payments timestamped AT OR AFTER engine stop within the post-stop window
        val elapsedSinceStopMs = timestampMs - lastEngineStopMs
        val nearEngineStop = lastEngineStopMs > 0L && elapsedSinceStopMs in 0L..stopWindowMs

        val confidence = when {
            matchesFuelKeyword && nearEngineStop -> PaymentMatchConfidence.MERCHANT_AND_STOP
            matchesFuelKeyword -> PaymentMatchConfidence.MERCHANT_ONLY
            nearEngineStop -> PaymentMatchConfidence.STOP_WINDOW_ONLY
            else -> return null
        }

        // Minimize PII: do not store arbitrary unverified payee names on STOP_WINDOW_ONLY matches
        val safeMerchant = if (matchesFuelKeyword) extractedMerchant else null

        return ParsedFuelPayment(
            amountInr = amount,
            merchant = safeMerchant,
            packageName = packageName,
            timestampMs = timestampMs,
            confidence = confidence,
        )
    }
}

class FuelPaymentNotificationListener : NotificationListenerService() {
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("CarLogUpiListener", "Error handling UPI notification", throwable)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val dedupeMutex = Mutex()

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notif = sbn?.notification ?: return
        val app = applicationContext as? CarLogApp ?: return
        val cfg = app.configStore.current()
        if (!cfg.upiAutoFillupEnabled) return

        val extras = notif.extras ?: return
        val title = extras.getCharSequence("android.title")?.toString() ?: ""
        val text = UpiPaymentParser.combineNotificationText(
            shortText = extras.getCharSequence("android.text")?.toString(),
            bigText = extras.getCharSequence("android.bigText")?.toString(),
        )

        val parsed = UpiPaymentParser.parse(
            packageName = sbn.packageName,
            title = title,
            text = text,
            timestampMs = sbn.postTime,
            lastEngineStopMs = app.configStore.lastEngineStopMillis(),
            knownMerchants = app.configStore.knownFuelMerchants(),
        ) ?: return

        scope.launch {
            val entity = dedupeMutex.withLock {
                // Deduplicate identical amount within last 5 minutes (e.g. GPay + Bank SMS for the same payment)
                val recent = app.database.dao().getFillupsAsc().takeLast(5)
                val nowMs = parsed.timestampMs
                val duplicate = recent.any { f ->
                    abs(f.amountInr - parsed.amountInr) < 1.0 &&
                        runCatching { abs(java.time.Instant.parse(f.t).toEpochMilli() - nowMs) < 5 * 60 * 1000L }.getOrDefault(false)
                }
                if (duplicate) return@withLock null

                app.repository.addFillup(
                    amountInr = parsed.amountInr,
                    litres = null,
                    pricePerLitre = null,
                    odometerKm = null,
                    fullTank = false,
                    status = "pending",
                    source = "upi_notification",
                    merchant = parsed.merchant,
                    notes = "Auto-captured (${parsed.confidence.name})",
                    timestampIso = java.time.Instant.ofEpochMilli(parsed.timestampMs).toString(),
                )
            } ?: return@launch

            NotificationHelper.postPendingUpiFillup(
                context = applicationContext,
                fillupId = entity.id,
                amountInr = entity.amountInr,
                litres = entity.litres,
                merchant = entity.merchant,
            )
        }
    }
}

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val fillupId = intent.getStringExtra(EXTRA_FILLUP_ID) ?: return
        val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1)
        val app = context.applicationContext as? CarLogApp ?: return
        val pendingResult = goAsync()

        app.appScope.launch {
            try {
                withTimeout(8_000L) {
                    when (intent.action) {
                        ACTION_CONFIRM_FULL -> app.repository.confirmFillup(fillupId, fullTank = true)
                        ACTION_CONFIRM_PARTIAL -> app.repository.confirmFillup(fillupId, fullTank = false)
                        ACTION_IGNORE_FILLUP -> app.repository.deleteFillup(fillupId)
                    }
                    if (notifId >= 0) {
                        NotificationManagerCompat.from(context).cancel(notifId)
                    }
                }
            } catch (t: Throwable) {
                Log.w("CarLogNotifAction", "Notification action ${intent.action} failed", t)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_CONFIRM_FULL = "com.carlog.app.action.CONFIRM_FILLUP_FULL"
        const val ACTION_CONFIRM_PARTIAL = "com.carlog.app.action.CONFIRM_FILLUP_PARTIAL"
        const val ACTION_IGNORE_FILLUP = "com.carlog.app.action.IGNORE_FILLUP"
        const val EXTRA_FILLUP_ID = "fillup_id"
        const val EXTRA_NOTIF_ID = "notif_id"
    }
}
