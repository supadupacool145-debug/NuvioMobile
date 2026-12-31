package com.nuvio.app.features.player.cast

import android.app.ActivityManager
import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager

/** What decides whether the TV can reach the phone, in a few words for the log. */
@Suppress("DEPRECATION")
internal fun phoneState(context: Context): String = runCatching {
    val isScreenOn = context.getSystemService(PowerManager::class.java).isInteractive
    val isUnrestricted = context.getSystemService(PowerManager::class.java)
        .isIgnoringBatteryOptimizations(context.packageName)
    val process = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState)
    val isInFront = process.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    val wifi = context.getSystemService(WifiManager::class.java).connectionInfo
    "screen ${if (isScreenOn) "on" else "off"}, app ${if (isInFront) "in front" else "behind"}, " +
        "battery ${if (isUnrestricted) "unrestricted" else "restricted"}, " +
        "Wi-Fi ${wifi?.rssi} dBm ${wifi?.linkSpeed} Mbps ${wifi?.frequency} MHz"
}.getOrDefault("unknown")
