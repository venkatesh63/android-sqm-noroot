package com.actcake.shaper

import actcake.Actcake
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor

class CakeVpnService : VpnService() {
    private var vpnInterface: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopShaping()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                val down = intent.getDoubleExtra("down", 300.0)
                val up = intent.getDoubleExtra("up", 300.0)
                val pct = intent.getDoubleExtra("pct", 96.0)
                val rtt = intent.getLongExtra("rtt", 100L)
                val overhead = intent.getLongExtra("overhead", 18L)
                Actcake.update(down, up, pct, rtt, overhead)
                return START_STICKY
            }
            else -> {
                val down = intent?.getDoubleExtra("down", 300.0) ?: 300.0
                val up = intent?.getDoubleExtra("up", 300.0) ?: 300.0
                val pct = intent?.getDoubleExtra("pct", 96.0) ?: 96.0
                val rtt = intent?.getLongExtra("rtt", 100L) ?: 100L
                val overhead = intent?.getLongExtra("overhead", 18L) ?: 18L
                startShaping(down, up, pct, rtt, overhead)
                return START_STICKY
            }
        }
    }

    private fun startShaping(down: Double, up: Double, pct: Double, rtt: Long, overhead: Long) {
        stopShaping()
        startForegroundNotification()

        val builder = Builder()
            .setSession("ACT CAKE Shaper")
            .setMtu(1500)
            .addAddress("10.215.0.1", 30)
            .addRoute("0.0.0.0", 0)
            .addAddress("fd00:215::1", 126)
            .addRoute("::", 0)
            .addDnsServer("1.1.1.1")
            .addDnsServer("8.8.8.8")

        try {
            builder.addDisallowedApplication(packageName)
        } catch (_: Exception) {
        }

        val pfd = builder.establish() ?: return
        vpnInterface = pfd
        Actcake.start(pfd.fd.toLong(), down, up, pct, rtt, overhead)
    }

    private fun stopShaping() {
        try {
            Actcake.stop()
        } catch (_: Exception) {
        }
        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }
        vpnInterface = null
    }

    private fun startForegroundNotification() {
        val channelId = "act_cake_shaper"
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, "ACT CAKE Shaper", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = Notification.Builder(this, channelId)
            .setContentTitle("ACT CAKE Shaper Active")
            .setContentText("Shaping on-device network traffic (DRR + CoDel)")
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, notif)
        }
    }

    override fun onDestroy() {
        stopShaping()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.actcake.shaper.START"
        const val ACTION_UPDATE = "com.actcake.shaper.UPDATE"
        const val ACTION_STOP = "com.actcake.shaper.STOP"
    }
}
