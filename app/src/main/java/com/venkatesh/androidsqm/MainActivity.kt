package com.venkatesh.androidsqm

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    private lateinit var badgeStatus: TextView
    private lateinit var btnToggle: Button

    private lateinit var tvDlValue: TextView
    private lateinit var tvDlSub: TextView
    private lateinit var tvUlValue: TextView
    private lateinit var tvUlSub: TextView
    private lateinit var tvLatencyValue: TextView
    private lateinit var tvLatencySub: TextView
    private lateinit var tvDropsValue: TextView
    private lateinit var tvDropsSub: TextView

    private lateinit var graphView: ThroughputGraphView

    private lateinit var etDownloadMbps: EditText
    private lateinit var etUploadMbps: EditText
    private lateinit var etTargetMs: EditText
    private lateinit var chkGamePriority: CheckBox
    private lateinit var chkCustomDns: CheckBox
    private lateinit var tvFooter: TextView

    private var peakDl = 0.0
    private var peakUl = 0.0

    private val handler = Handler(Looper.getMainLooper())
    private val uiTicker = object : Runnable {
        override fun run() {
            refreshUi()
            handler.postDelayed(this, 250L)
        }
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startSqmService()
        } else {
            Toast.makeText(this, "VPN permission is required for no-root SQM", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        buildUi()
        loadConfigIntoUi()
    }

    override fun onResume() {
        super.onResume()
        handler.post(uiTicker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(uiTicker)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F172A"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        scroll.addView(root)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "AndroidSQM v2"
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        })
        titleCol.addView(TextView(this).apply {
            text = "No-Root FQ-CoDel + Reliable TCP/UDP Shaper"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
        })
        header.addView(titleCol)

        badgeStatus = TextView(this).apply {
            text = "● STOPPED"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            background = makeCardBg("#1E293B", 12)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        header.addView(badgeStatus)
        root.addView(header)

        btnToggle = Button(this).apply {
            text = "Start SQM"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = makeCardBg("#10B981", 14)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { topMargin = dp(14) }
            setOnClickListener { toggleSqm() }
        }
        root.addView(btnToggle)

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        val (dlCard, dlV, dlS) = createMetricCard("DOWNLOAD", "0.0 Mbps", "Peak: 0.0 | Q: 0", "#10B981")
        val (ulCard, ulV, ulS) = createMetricCard("UPLOAD", "0.0 Mbps", "Peak: 0.0 | Q: 0", "#38BDF8")
        tvDlValue = dlV; tvDlSub = dlS
        tvUlValue = ulV; tvUlSub = ulS

        (dlCard.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        row1.addView(dlCard)
        row1.addView(ulCard)
        root.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val (latCard, latV, latS) = createMetricCard("QUEUE SOJOURN", "0.0 ms", "DL 0.0 | UL 0.0 ms", "#FBBF24")
        val (drpCard, drpV, drpS) = createMetricCard("SESSIONS / DROPS", "0 TCP / 0 UDP", "Drops: 0 | Prio: 0", "#F43F5E")
        tvLatencyValue = latV; tvLatencySub = latS
        tvDropsValue = drpV; tvDropsSub = drpS

        (latCard.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        row2.addView(latCard)
        row2.addView(drpCard)
        root.addView(row2)

        graphView = ThroughputGraphView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(170)
            ).apply { topMargin = dp(14) }
        }
        root.addView(graphView)

        val cfgCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeCardBg("#1E293B", 16)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }

        cfgCard.addView(TextView(this).apply {
            text = "SHAPER CONFIGURATION (Set to ~85–90% of real speed)"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
        })

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        val (dlBox, etDl) = createInputField("Download (Mbps)", "90.0")
        val (ulBox, etUl) = createInputField("Upload (Mbps)", "90.0")
        val (tgBox, etTg) = createInputField("Target (ms)", "3.0")
        etDownloadMbps = etDl
        etUploadMbps = etUl
        etTargetMs = etTg

        (dlBox.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        (ulBox.layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        inputRow.addView(dlBox)
        inputRow.addView(ulBox)
        inputRow.addView(tgBox)
        cfgCard.addView(inputRow)

        chkGamePriority = CheckBox(this).apply {
            text = "Prioritize Gaming / DNS / Interactive Flows"
            isChecked = true
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        cfgCard.addView(chkGamePriority)

        chkCustomDns = CheckBox(this).apply {
            text = "Override DNS with 1.1.1.1 / 8.8.8.8 (Off = ISP/Wi-Fi DNS)"
            isChecked = false
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
        }
        cfgCard.addView(chkCustomDns)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }

        val btnGaming = Button(this).apply {
            text = "Gaming (3ms)"
            textSize = 12f
            setTextColor(Color.WHITE)
            background = makeCardBg("#334155", 10)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                etTargetMs.setText("3.0")
                chkGamePriority.isChecked = true
                applyLiveSettings()
            }
        }

        val btnBalanced = Button(this).apply {
            text = "Balanced (5ms)"
            textSize = 12f
            setTextColor(Color.WHITE)
            background = makeCardBg("#334155", 10)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                etTargetMs.setText("5.0")
                chkGamePriority.isChecked = true
                applyLiveSettings()
            }
        }

        val btnApply = Button(this).apply {
            text = "Apply Live"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            background = makeCardBg("#38BDF8", 10)
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f)
            setOnClickListener { applyLiveSettings() }
        }

        btnRow.addView(btnGaming)
        btnRow.addView(btnBalanced)
        btnRow.addView(btnApply)
        cfgCard.addView(btnRow)
        root.addView(cfgCard)

        tvFooter = TextView(this).apply {
            text = "100% On-Device Local VpnService — IPv6 pass-through enabled."
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        root.addView(tvFooter)

        setContentView(scroll)
    }

    private fun createMetricCard(
        title: String,
        initialValue: String,
        initialSub: String,
        accentHex: String
    ): Triple<LinearLayout, TextView, TextView> {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeCardBg("#1E293B", 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val bar = View(this).apply {
            setBackgroundColor(Color.parseColor(accentHex))
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(3)).apply { bottomMargin = dp(6) }
        }
        val tvTitle = TextView(this).apply {
            text = title
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
        }
        val tvVal = TextView(this).apply {
            text = initialValue
            textSize = 16.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#F8FAFC"))
        }
        val tvSub = TextView(this).apply {
            text = initialSub
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
        }

        card.addView(bar)
        card.addView(tvTitle)
        card.addView(tvVal)
        card.addView(tvSub)
        return Triple(card, tvVal, tvSub)
    }

    private fun createInputField(label: String, defaultVal: String): Pair<LinearLayout, EditText> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        box.addView(TextView(this).apply {
            text = label
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
        })
        val et = EditText(this).apply {
            setText(defaultVal)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 14f
            background = makeCardBg("#0F172A", 10)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }
        box.addView(et)
        return Pair(box, et)
    }

    private fun readConfigFromUi(): SqmConfig {
        val dl = etDownloadMbps.text.toString().toDoubleOrNull()?.coerceIn(0.5, 2000.0) ?: 90.0
        val ul = etUploadMbps.text.toString().toDoubleOrNull()?.coerceIn(0.5, 2000.0) ?: 90.0
        val tg = etTargetMs.text.toString().toDoubleOrNull()?.coerceIn(1.0, 50.0) ?: 3.0
        return SqmConfig(
            downloadMbps = dl,
            uploadMbps = ul,
            targetMs = tg,
            intervalMs = 100.0,
            gamePriority = chkGamePriority.isChecked,
            customDns = chkCustomDns.isChecked
        )
    }

    private fun loadConfigIntoUi() {
        val cfg = SqmConfig.load(this)
        etDownloadMbps.setText(String.format(Locale.US, "%.1f", cfg.downloadMbps))
        etUploadMbps.setText(String.format(Locale.US, "%.1f", cfg.uploadMbps))
        etTargetMs.setText(String.format(Locale.US, "%.1f", cfg.targetMs))
        chkGamePriority.isChecked = cfg.gamePriority
        chkCustomDns.isChecked = cfg.customDns
    }

    private fun toggleSqm() {
        if (SqmVpnService.isRunning) {
            val stopIntent = Intent(this, SqmVpnService::class.java).apply {
                action = SqmVpnService.ACTION_STOP
            }
            startService(stopIntent)
            tvFooter.text = "SQM stopped. Traffic flowing directly."
        } else {
            val cfg = readConfigFromUi()
            SqmConfig.save(this, cfg)
            peakDl = 0.0
            peakUl = 0.0

            val prep = VpnService.prepare(this)
            if (prep != null) {
                vpnPermissionLauncher.launch(prep)
            } else {
                startSqmService()
            }
        }
    }

    private fun startSqmService() {
        val startIntent = Intent(this, SqmVpnService::class.java).apply {
            action = SqmVpnService.ACTION_START
        }
        ContextCompat.startForegroundService(this, startIntent)
        tvFooter.text = "Active — Reliable TCP/UDP + FQ-CoDel shaping."
    }

    private fun applyLiveSettings() {
        val cfg = readConfigFromUi()
        SqmConfig.save(this, cfg)
        if (SqmVpnService.isRunning) {
            val updIntent = Intent(this, SqmVpnService::class.java).apply {
                action = SqmVpnService.ACTION_UPDATE
            }
            startService(updIntent)
            tvFooter.text = String.format(
                Locale.US,
                "Live updated: %.1f Mbps down / %.1f Mbps up (Target %.1f ms)",
                cfg.downloadMbps, cfg.uploadMbps, cfg.targetMs
            )
        } else {
            tvFooter.text = "Settings saved. Tap Start SQM to activate."
        }
    }

    private fun refreshUi() {
        val t = SqmVpnService.sampleTelemetry()
        if (t.downloadMbps > peakDl) peakDl = t.downloadMbps
        if (t.uploadMbps > peakUl) peakUl = t.uploadMbps

        if (t.isRunning) {
            badgeStatus.text = "● ACTIVE"
            badgeStatus.setTextColor(Color.parseColor("#10B981"))
            btnToggle.text = "Stop SQM"
            btnToggle.background = makeCardBg("#F43F5E", 14)
        } else {
            badgeStatus.text = "● STOPPED"
            badgeStatus.setTextColor(Color.parseColor("#94A3B8"))
            btnToggle.text = "Start SQM"
            btnToggle.background = makeCardBg("#10B981", 14)
        }

        tvDlValue.text = String.format(Locale.US, "%.1f Mbps", t.downloadMbps)
        tvDlSub.text = String.format(Locale.US, "Peak: %.1f | Q: %d", peakDl, t.downloadQueueDepth)

        tvUlValue.text = String.format(Locale.US, "%.1f Mbps", t.uploadMbps)
        tvUlSub.text = String.format(Locale.US, "Peak: %.1f | Q: %d", peakUl, t.uploadQueueDepth)

        val maxSojourn = max(t.downloadSojournMs, t.uploadSojournMs)
        tvLatencyValue.text = String.format(Locale.US, "%.1f ms", maxSojourn)
        tvLatencySub.text = String.format(Locale.US, "DL %.1f | UL %.1f ms", t.downloadSojournMs, t.uploadSojournMs)

        tvDropsValue.text = String.format(Locale.US, "%d TCP / %d UDP", t.tcpSessions, t.udpSessions)
        tvDropsSub.text = String.format(Locale.US, "Drops: %,d | Prio: %,d", t.totalDropped, t.priorityPackets)

        graphView.pushSample(t.downloadMbps, t.uploadMbps)
    }

    private fun makeCardBg(hexColor: String, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(hexColor))
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
