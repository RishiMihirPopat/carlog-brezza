package com.carlog.app.service

import android.annotation.SuppressLint
import android.app.UiModeManager
import android.bluetooth.BluetoothDevice
import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import com.carlog.app.CarLogApp

/**
 * Primary zero-touch trigger: Android CompanionDeviceService binds automatically when
 * `OBDII` (00:1D:A5:68:98:8A) comes into Bluetooth range, granting the official FGS launch exemption.
 */
@RequiresApi(Build.VERSION_CODES.S)
class ObdCompanionService : CompanionDeviceService() {
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        if (Build.VERSION.SDK_INT >= 33) {
            triggerIfEnabled()
        }
    }

    @Deprecated("Required for Android 12 (API 31-32)")
    override fun onDeviceAppeared(address: String) {
        triggerIfEnabled()
    }

    override fun onDeviceDisappeared(associationInfo: AssociationInfo) = Unit

    @Deprecated("Required for Android 12 (API 31-32)")
    override fun onDeviceDisappeared(address: String) = Unit

    private fun triggerIfEnabled() {
        val app = applicationContext as? CarLogApp ?: return
        if (app.configStore.current().autoConnectEnabled) {
            runCatching { DriveSessionForegroundService.start(applicationContext) }
        }
    }
}

/**
 * Secondary zero-touch trigger: wakes CarLog when Wireless Android Auto enters Car Mode
 * or when the phone's Bluetooth connects to OBDII / Brezza SmartPlay.
 */
class CarModeBroadcastReceiver : BroadcastReceiver() {
    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? CarLogApp ?: return
        val cfg = app.configStore.current()
        if (!cfg.autoConnectEnabled) return

        when (intent.action) {
            UiModeManager.ACTION_ENTER_CAR_MODE -> {
                runCatching { DriveSessionForegroundService.start(context) }
            }
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                val addr = device?.address?.uppercase(java.util.Locale.US) ?: ""
                val name = runCatching { device?.name?.uppercase(java.util.Locale.US) ?: "" }.getOrDefault("")
                if (addr == cfg.adapterMac.uppercase(java.util.Locale.US) || name.contains("OBD") || name.contains("SUZUKI") || name.contains("AAWireless", ignoreCase = true) || name.contains("ANDROIDAUTO")) {
                    runCatching { DriveSessionForegroundService.start(context) }
                }
            }
        }
    }
}
