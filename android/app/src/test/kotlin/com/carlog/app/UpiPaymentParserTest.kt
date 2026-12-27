package com.carlog.app

import com.carlog.app.service.PaymentMatchConfidence
import com.carlog.app.service.UpiPaymentParser
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class UpiPaymentParserTest {
    @Test
    fun parsesIndianUpiAndBankFuelNotificationsAndRejectsNonFuel() {
        val now = 1_765_880_000_000L

        // 1. Google Pay at HPCL pump right after engine shutoff
        val gpay = UpiPaymentParser.parse(
            packageName = "com.google.android.apps.nbu.paisa.user",
            title = "You paid ₹2,000.00",
            text = "Paid ₹2,000.00 to HPCL KUKATPALLY via UPI",
            timestampMs = now,
            lastEngineStopMs = now - 120_000L,
        )
        assertThat(gpay).isNotNull()
        assertThat(gpay!!.amountInr).isWithin(0.01).of(2000.0)
        assertThat(gpay.merchant).contains("HPCL")
        assertThat(gpay.confidence).isEqualTo(PaymentMatchConfidence.MERCHANT_AND_STOP)

        // 2. Bank SMS for Bharat Petroleum even without recent stop
        val sms = UpiPaymentParser.parse(
            packageName = "com.google.android.apps.messaging",
            title = "HDFCBK",
            text = "Rs.1500.00 debited from A/c XX1234 via UPI to BHARAT PETROLEUM FUEL",
            timestampMs = now,
            lastEngineStopMs = 0L,
        )
        assertThat(sms).isNotNull()
        assertThat(sms!!.amountInr).isWithin(0.01).of(1500.0)
        assertThat(sms.confidence).isEqualTo(PaymentMatchConfidence.MERCHANT_ONLY)

        // 3. Unlabeled local pump name within 4 minutes of engine shutoff -> STOP_WINDOW_ONLY
        val unlabeled = UpiPaymentParser.parse(
            packageName = "com.phonepe.app",
            title = "Payment successful",
            text = "Paid ₹1,800 to SRI SAI ENTERPRISES",
            timestampMs = now,
            lastEngineStopMs = now - 240_000L,
        )
        assertThat(unlabeled).isNotNull()
        assertThat(unlabeled!!.confidence).isEqualTo(PaymentMatchConfidence.STOP_WINDOW_ONLY)

        // 4. Reject Swiggy / Amazon / Credit / OTP
        assertThat(
            UpiPaymentParser.parse(
                "com.google.android.apps.nbu.paisa.user",
                "Paid ₹650",
                "Paid ₹650 to SWIGGY via UPI",
                now,
                now - 60_000L,
            )
        ).isNull()

        assertThat(
            UpiPaymentParser.parse(
                "com.google.android.apps.messaging",
                "HDFCBK",
                "Rs.2000.00 credited to your A/c from friend",
                now,
                now - 60_000L,
            )
        ).isNull()

        // 5. STOP_WINDOW_ONLY must omit unverified personal payee names for PII minimization
        assertThat(unlabeled.merchant).isNull()

        // 6. Payment BEFORE engine stop must NOT trigger STOP_WINDOW_ONLY (asymmetric window)
        assertThat(
            UpiPaymentParser.parse(
                packageName = "com.phonepe.app",
                title = "Payment successful",
                text = "Paid ₹1,800 to JOHN DOE",
                timestampMs = now - 60_000L,
                lastEngineStopMs = now,
            )
        ).isNull()

        // 7. Amazon Pay fuel payment is accepted, while Amazon shopping order is still rejected
        val amazonPayFuel = UpiPaymentParser.parse(
            packageName = "in.amazon.mShop.android.shopping",
            title = "Amazon Pay",
            text = "Paid ₹2,100 to INDIAN OIL PETROL PUMP via Amazon Pay UPI",
            timestampMs = now,
            lastEngineStopMs = now - 120_000L,
        )
        assertThat(amazonPayFuel).isNotNull()
        assertThat(amazonPayFuel!!.amountInr).isWithin(0.01).of(2100.0)
        assertThat(amazonPayFuel.confidence).isEqualTo(PaymentMatchConfidence.MERCHANT_AND_STOP)

        assertThat(
            UpiPaymentParser.parse(
                packageName = "com.google.android.apps.nbu.paisa.user",
                title = "You paid ₹1,499",
                text = "Paid ₹1,499 to AMAZON SELLER SERVICES via UPI",
                timestampMs = now,
                lastEngineStopMs = now - 60_000L,
            )
        ).isNull()

        // 8. Notification text helper preserves full bigText when shortText is truncated
        val combined = UpiPaymentParser.combineNotificationText(
            shortText = "Paid ₹2,000...",
            bigText = "Paid ₹2,000.00 to HPCL KUKATPALLY via UPI Ref 123456",
        )
        assertThat(combined).contains("HPCL KUKATPALLY")
    }
}
