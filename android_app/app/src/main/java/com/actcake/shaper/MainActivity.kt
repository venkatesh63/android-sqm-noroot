package com.actcake.shaper

import actcake.Actcake
import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

class MainActivity : AppCompatActivity() {
    private lateinit var downInput: EditText
    private lateinit var upInput: EditText
    private lateinit var rttInput: EditText
    private lateinit var overheadInput: EditText
    private lateinit var pctSeek: SeekBar
    private lateinit var pctText: TextView
    private lateinit var statsText: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var lastDownBytes = 0L
    private var lastUpBytes = 0L

    private val vpnLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            sendServiceIntent(CakeVpnService.ACTION_START)
        }
    }

    private val statsRunnable = object : Runnable {
        override fun run() {
            try {
                val json = JSONObject(Actcake.getStatsJson())
                val running = json.optBoolean("running", false)
                val downBytes = json.optLong("downBytes", 0L)
                val upBytes = json.optLong("upBytes", 0L)
                val downDrops = json.optLong("downDrops", 0L)
                val upDrops = json.optLong("upDrops", 0L)
                val flows = json.optLong("activeFlows", 0L)

                val downMbps = if (downBytes >= lastDownBytes) ((downBytes - lastDownBytes) * 8.0) / 1e6 else 0.0
                val upMbps = if (upBytes >= lastUpBytes) ((upBytes - lastUpBytes) * 8.0) / 1e6 else 0.0
                lastDownBytes = downBytes
                lastUpBytes = upBytes

                statsText.text = if (running) {
                    "Status: ACTIVE (On-Device Local VPN)\nDown: %.2f Mbps | Up: %.2f Mbps\nCoDel Drops (D/U): %d / %d | Flows: %d"
                        .format(downMbps, upMbps, downDrops, upDrops, flows)
                } else {
                    "Status: Stopped"
                }
            } catch (_: Exception) {
            }
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
            setBackgroundColor(Color.parseColor("#181C20"))
        }

        fun makeLabel(text: String) = TextView(this).apply {
            this.text = text
            setTextColor(Color.LTGRAY)
            setPadding(0, 18, 0, 6)
        }

        fun makeInput(defaultVal: String, decimal: Boolean = true) = EditText(this).apply {
            setText(defaultVal)
            setTextColor(Color.WHITE)
            inputType = if (decimal) {
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            } else {
                InputType.TYPE_CLASS_NUMBER
            }
        }

        downInput = makeInput("300")
        upInput = makeInput("300")
        rttInput = makeInput("100", decimal = false)
        overheadInput = makeInput("18", decimal = false)

        pctText = TextView(this).apply {
            setTextColor(Color.parseColor("#4DB6AC"))
            setPadding(0, 20, 0, 6)
        }
        pctSeek = SeekBar(this).apply {
            max = 14
            progress = 11
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) = refreshPctLabel()
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val startBtn = Button(this).apply {
            text = "Start Shaping"
            setBackgroundColor(Color.parseColor("#00897B"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                val prep = VpnService.prepare(this@MainActivity)
                if (prep != null) vpnLauncher.launch(prep) else sendServiceIntent(CakeVpnService.ACTION_START)
            }
        }

        val updateBtn = Button(this).apply {
            text = "Update Live"
            setOnClickListener { sendServiceIntent(CakeVpnService.ACTION_UPDATE) }
        }

        val stopBtn = Button(this).apply {
            text = "Stop Shaping"
            setBackgroundColor(Color.parseColor("#B71C1C"))
            setTextColor(Color.WHITE)
            setOnClickListener { sendServiceIntent(CakeVpnService.ACTION_STOP) }
        }

        statsText = TextView(this).apply {
            text = "Status: Stopped"
            setTextColor(Color.WHITE)
            setPadding(0, 24, 0, 12)
        }

        root.addView(makeLabel("Provisioned Download (Mbps)"))
        root.addView(downInput)
        root.addView(makeLabel("Provisioned Upload (Mbps)"))
        root.addView(upInput)
        root.addView(pctText)
        root.addView(pctSeek)
        root.addView(makeLabel("RTT (ms) [CoDel interval]"))
        root.addView(rttInput)
        root.addView(makeLabel("Packet Overhead (bytes, IPoE = 18)"))
        root.addView(overheadInput)
        root.addView(startBtn)
        root.addView(updateBtn)
        root.addView(stopBtn)
        root.addView(statsText)

        setContentView(ScrollView(this).apply { addView(root) })
        refreshPctLabel()
        handler.post(statsRunnable)
    }

    private fun currentPct(): Double = (85 + pctSeek.progress).toDouble()

    private fun refreshPctLabel() {
        val pct = currentPct()
        val d = (downInput.text.toString().toDoubleOrNull() ?: 0.0) * pct / 100.0
        val u = (upInput.text.toString().toDoubleOrNull() ?: 0.0) * pct / 100.0
        pctText.text = "Shaper Limit: %.0f%% (ACT 95%%–97%%) -> Down %.1f / Up %.1f Mbps".format(pct, d, u)
    }

    private fun sendServiceIntent(action: String) {
        val intent = Intent(this, CakeVpnService::class.java).apply {
            this.action = action
            putExtra("down", downInput.text.toString().toDoubleOrNull() ?: 300.0)
            putExtra("up", upInput.text.toString().toDoubleOrNull() ?: 300.0)
            putExtra("pct", currentPct())
            putExtra("rtt", rttInput.text.toString().toLongOrNull() ?: 100L)
            putExtra("overhead", overheadInput.text.toString().toLongOrNull() ?: 18L)
        }
        if (action == CakeVpnService.ACTION_START && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(statsRunnable)
        super.onDestroy()
    }
}
