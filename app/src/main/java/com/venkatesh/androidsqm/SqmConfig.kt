package com.venkatesh.androidsqm

import android.content.Context

data class SqmConfig(
    val downloadMbps: Double = 90.0,
    val uploadMbps: Double = 90.0,
    val targetMs: Double = 3.0,
    val intervalMs: Double = 100.0,
    val gamePriority: Boolean = true,
    val customDns: Boolean = false
) {
    companion object {
        private const val PREFS = "android_sqm_prefs"

        fun load(context: Context): SqmConfig {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return SqmConfig(
                downloadMbps = p.getFloat("dl_mbps", 90.0f).toDouble(),
                uploadMbps = p.getFloat("ul_mbps", 90.0f).toDouble(),
                targetMs = p.getFloat("target_ms", 3.0f).toDouble(),
                intervalMs = 100.0,
                gamePriority = p.getBoolean("game_prio", true),
                customDns = p.getBoolean("custom_dns", false)
            )
        }

        fun save(context: Context, cfg: SqmConfig) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putFloat("dl_mbps", cfg.downloadMbps.toFloat())
                .putFloat("ul_mbps", cfg.uploadMbps.toFloat())
                .putFloat("target_ms", cfg.targetMs.toFloat())
                .putBoolean("game_prio", cfg.gamePriority)
                .putBoolean("custom_dns", cfg.customDns)
                .apply()
        }
    }
}

data class SqmTelemetry(
    val isRunning: Boolean = false,
    val downloadMbps: Double = 0.0,
    val uploadMbps: Double = 0.0,
    val downloadSojournMs: Double = 0.0,
    val uploadSojournMs: Double = 0.0,
    val downloadQueueDepth: Int = 0,
    val uploadQueueDepth: Int = 0,
    val activeFlows: Int = 0,
    val totalDropped: Long = 0L,
    val priorityPackets: Long = 0L,
    val tcpSessions: Int = 0,
    val udpSessions: Int = 0
)
