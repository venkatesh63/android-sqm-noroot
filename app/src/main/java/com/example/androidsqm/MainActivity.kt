package com.example.androidsqm

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    SqmNoRootScreen()
                }
            }
        }
    }
}

@Composable
fun SqmNoRootScreen() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("sqm_prefs", Context.MODE_PRIVATE) }
    val dashboard by SqmVpnService.dashboard.collectAsState()

    var downKbps by remember { mutableStateOf(prefs.getString("down_kbps", "185000") ?: "185000") }
    var upKbps by remember { mutableStateOf(prefs.getString("up_kbps", "185000") ?: "185000") }
    var overhead by remember { mutableStateOf(prefs.getString("overhead", "0") ?: "0") }
    var targetMs by remember { mutableStateOf(prefs.getString("target_ms", "5") ?: "5") }
    var intervalMs by remember { mutableStateOf(prefs.getString("interval_ms", "100") ?: "100") }
    var selectedMode by remember {
        val saved = prefs.getString("mode", ShaperMode.FQ_CODEL.name) ?: ShaperMode.FQ_CODEL.name
        mutableStateOf(runCatching { ShaperMode.valueOf(saved) }.getOrDefault(ShaperMode.FQ_CODEL))
    }

    fun saveAndLaunchService() {
        val d = downKbps.toIntOrNull() ?: 185000
        val u = upKbps.toIntOrNull() ?: 185000
        val oh = overhead.toIntOrNull() ?: 0
        val tgt = targetMs.toIntOrNull() ?: 5
        val intv = intervalMs.toIntOrNull() ?: 100

        prefs.edit()
            .putString("down_kbps", d.toString())
            .putString("up_kbps", u.toString())
            .putString("overhead", oh.toString())
            .putString("target_ms", tgt.toString())
            .putString("interval_ms", intv.toString())
            .putString("mode", selectedMode.name)
            .apply()

        val intent = Intent(context, SqmVpnService::class.java).apply {
            action = SqmVpnService.ACTION_START
            putExtra(SqmVpnService.EXTRA_DOWN_KBPS, d)
            putExtra(SqmVpnService.EXTRA_UP_KBPS, u)
            putExtra(SqmVpnService.EXTRA_OVERHEAD, oh)
            putExtra(SqmVpnService.EXTRA_TARGET_MS, tgt)
            putExtra(SqmVpnService.EXTRA_INTERVAL_MS, intv)
            putExtra(SqmVpnService.EXTRA_MODE, selectedMode.name)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            saveAndLaunchService()
        }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        val prep = VpnService.prepare(context)
        if (prep != null) {
            vpnPermissionLauncher.launch(prep)
        } else {
            saveAndLaunchService()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Android SQM / AQM (No Root v1.3)", style = MaterialTheme.typography.headlineSmall)
        Text(
            "High-speed 200 Mbps edition: 64 KB scaled burst, batch NIO reads, 256 KB sockets & saved presets.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = downKbps,
                onValueChange = { downKbps = it.filter(Char::isDigit) },
                label = { Text("Download (kbps)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                enabled = !dashboard.isRunning,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = upKbps,
                onValueChange = { upKbps = it.filter(Char::isDigit) },
                label = { Text("Upload (kbps)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                enabled = !dashboard.isRunning,
                modifier = Modifier.weight(1f)
            )
        }

        Text("Queue Discipline Mode", style = MaterialTheme.typography.labelLarge)
        ShaperMode.entries.forEach { mode ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(
                    selected = selectedMode == mode,
                    onClick = { if (!dashboard.isRunning) selectedMode = mode },
                    enabled = !dashboard.isRunning
                )
                Text(mode.label, modifier = Modifier.padding(start = 4.dp))
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = overhead,
                onValueChange = { overhead = it.filter(Char::isDigit) },
                label = { Text("Overhead (B)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                enabled = !dashboard.isRunning,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = targetMs,
                onValueChange = { targetMs = it.filter(Char::isDigit) },
                label = { Text("Target (ms)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                enabled = !dashboard.isRunning,
                modifier = Modifier.weight(1f)
            )
            OutlinedTextField(
                value = intervalMs,
                onValueChange = { intervalMs = it.filter(Char::isDigit) },
                label = { Text("Interval (ms)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                enabled = !dashboard.isRunning,
                modifier = Modifier.weight(1f)
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                modifier = Modifier.weight(1f),
                enabled = !dashboard.isRunning,
                onClick = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        val prep = VpnService.prepare(context)
                        if (prep != null) vpnPermissionLauncher.launch(prep) else saveAndLaunchService()
                    }
                }
            ) { Text("Start SQM") }

            OutlinedButton(
                modifier = Modifier.weight(1f),
                enabled = dashboard.isRunning,
                onClick = {
                    val intent = Intent(context, SqmVpnService::class.java).apply {
                        action = SqmVpnService.ACTION_STOP
                    }
                    context.startService(intent)
                }
            ) { Text("Stop") }
        }

        Text(dashboard.statusMessage, color = MaterialTheme.colorScheme.primary)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("Live Userspace AQM Stats", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = buildString {
                        val d = dashboard.downloadStats
                        val u = dashboard.uploadStats
                        appendLine("DOWNLOAD (Ingress Shaper)")
                        appendLine("  Rate: ${d.currentKbps} kbps | Flows: ${d.activeFlows}")
                        appendLine("  Pkts: ${d.packetsForwarded} | CoDel Drops: ${d.codelDrops} | Tail: ${d.tailDrops}")
                        appendLine("  Avg Queue Delay: ${"%.2f".format(d.avgSojournMs)} ms")
                        appendLine()
                        appendLine("UPLOAD (Egress Shaper)")
                        appendLine("  Rate: ${u.currentKbps} kbps | Flows: ${u.activeFlows}")
                        appendLine("  Pkts: ${u.packetsForwarded} | CoDel Drops: ${u.codelDrops} | Tail: ${u.tailDrops}")
                        append("  Avg Queue Delay: ${"%.2f".format(u.avgSojournMs)} ms")
                    },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp
                )
            }
        }
    }
}
