package com.phuc.kinox

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager

internal object NetworkWorkState {
    @Volatile var nativeStreaming = false
    @Volatile var browserStreaming = false
    @Volatile var theaterStreaming = false
    fun streaming(): Boolean = nativeStreaming || browserStreaming || theaterStreaming || PlaybackControl.playing

    fun snapshot(context: Context): NetworkProfile {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = runCatching { cm?.let { it.getNetworkCapabilities(it.activeNetwork) } }.getOrNull()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val memory = ActivityManager.MemoryInfo()
        runCatching { am?.getMemoryInfo(memory) }
        val constrained = am == null || am.isLowRamDevice || am.memoryClass <= 128 ||
            (memory.totalMem > 0 && memory.totalMem < 3L * 1024 * 1024 * 1024) ||
            memory.lowMemory || pm?.isPowerSaveMode == true ||
            (Build.VERSION.SDK_INT >= 29 && runCatching {
                (pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE) >= PowerManager.THERMAL_STATUS_MODERATE
            }.getOrDefault(false))
        return networkProfile(
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true,
            caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true,
            caps?.linkDownstreamBandwidthKbps ?: 0, constrained
        )
    }
}
