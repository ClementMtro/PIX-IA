package com.pixia.litertserver

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Debug
import kotlinx.serialization.Serializable

@Serializable
data class MetricsData(
    val ramTotalMb: Long,
    val ramAvailMb: Long,
    val ramAppMb: Long,
    val tempC: Float
)

class SystemMetricsHelper(private val context: Context) {
    fun getMetrics(): MetricsData {
        // System RAM
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memoryInfo)
        
        val ramTotalMb = memoryInfo.totalMem / (1024 * 1024)
        val ramAvailMb = memoryInfo.availMem / (1024 * 1024)
        
        // App RAM
        val debugMemInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(debugMemInfo)
        val ramAppMb = debugMemInfo.totalPss.toLong() / 1024
        
        // Temperature (Battery)
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temp = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val tempC = temp / 10f
        
        return MetricsData(
            ramTotalMb = ramTotalMb,
            ramAvailMb = ramAvailMb,
            ramAppMb = ramAppMb,
            tempC = tempC
        )
    }
}
