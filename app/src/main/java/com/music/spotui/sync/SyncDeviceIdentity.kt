package com.music.spotui.sync

import android.content.Context
import android.provider.Settings
import java.util.Locale
import java.util.UUID

internal object SyncDeviceIdentity {
    private const val PREFIX = "android-"

    fun id(context: Context): String {
        val prefs = context.getSharedPreferences("google_device_sync_config", 0)
        val old = prefs.getString("device", null)
        val scopedId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        val id = scopedId?.takeIf { it.isNotBlank() && it != "9774d56d682e549c" }
            ?.let { PREFIX + SyncTree.digest(it).take(32) } ?: old ?: UUID.randomUUID().toString()
        if (id != old) prefs.edit().putString("device", id).apply()
        return id
    }

    /** Old installation UUIDs carry no hardware identity. Only hide stale rows beside a known model. */
    fun visibleDevices(devices: List<GoogleDeviceSync.Device>): List<GoogleDeviceSync.Device> {
        val stable = devices.filter { it.id.startsWith(PREFIX) }
            .groupBy { it.name.trim().lowercase(Locale.ROOT) }
        return devices.filter { device ->
            device.online || device.id.startsWith(PREFIX) ||
                stable[device.name.trim().lowercase(Locale.ROOT)].orEmpty().none {
                    device.kind.isBlank() || it.kind.isBlank() || device.kind == it.kind
                }
        }
    }
}
