package com.example.trafficrouter

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import android.widget.Button
import android.widget.EditText
import androidx.core.widget.doAfterTextChanged
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.materialswitch.MaterialSwitch
import com.example.trafficrouter.TrafficMonitor.Group
import com.example.trafficrouter.TrafficMonitor.GroupStat
import com.example.trafficrouter.vpn.TrafficVpnService
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvUptime: TextView
    private lateinit var tvOpera: TextView
    private lateinit var tvMt5: TextView
    private lateinit var tvUsage: TextView
    private lateinit var tvError: TextView
    private lateinit var tvBlocked: TextView
    private lateinit var tvToday: TextView

    private val vpnPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == RESULT_OK) startVpn()
            else Toast.makeText(this, "VPN permission denied", Toast.LENGTH_SHORT).show()
        }

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { requestVpn() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvUptime = findViewById(R.id.tvUptime)
        tvOpera = findViewById(R.id.tvOpera)
        tvMt5 = findViewById(R.id.tvMt5)
        tvUsage = findViewById(R.id.tvUsage)
        tvError = findViewById(R.id.tvError)
        tvBlocked = findViewById(R.id.tvBlocked)
        tvToday = findViewById(R.id.tvToday)

        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        val swLock = findViewById<MaterialSwitch>(R.id.swLock)
        swLock.isChecked = prefs.getBoolean("lock", false)
        val etCap = findViewById<EditText>(R.id.etCap)
        etCap.setText(prefs.getInt("cap_mb", 0).toString())
        etCap.doAfterTextChanged {
            prefs.edit().putInt("cap_mb", it.toString().toIntOrNull() ?: 0).apply()
            TrafficMonitor.loadSettings(this); TrafficMonitor.publish()
        }
        swLock.setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean("lock", on).apply()
            Toast.makeText(this, "Applies the next time you press Start", Toast.LENGTH_SHORT).show()
        }

        TrafficMonitor.load(this)

        findViewById<Button>(R.id.btnStart).setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS) else requestVpn()
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            startService(Intent(this, TrafficVpnService::class.java).setAction(TrafficVpnService.ACTION_STOP))
        }
        findViewById<Button>(R.id.btnReset).setOnClickListener { TrafficMonitor.reset(this) }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                TrafficMonitor.state.collect { render(it) }
            }
        }
    }

    private fun requestVpn() {
        val intent = VpnService.prepare(this)
        if (intent != null) vpnPermission.launch(intent) else startVpn()
    }

    private fun startVpn() {
        startForegroundService(
            Intent(this, TrafficVpnService::class.java).setAction(TrafficVpnService.ACTION_START)
        )
    }

    private fun bytes(v: Long): String = Formatter.formatFileSize(this, v)

    private fun render(s: TrafficMonitor.Snapshot) {
        tvStatus.text = if (s.running) "● VPN running" else "○ VPN stopped"
        tvUptime.text = if (s.running) {
            val sec = (System.currentTimeMillis() - s.startedAt) / 1000
            "Up %02d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60)
        } else ""
        tvError.text = s.error ?: ""
        tvToday.text = when {
            s.capBytes <= 0 -> "Today: ${bytes(s.dayBytes)} (no daily limit)"
            s.dayBytes >= s.capBytes -> "Today: ${bytes(s.dayBytes)} / ${bytes(s.capBytes)} – LIMIT REACHED, all traffic blocked until tomorrow"
            else -> "Today: ${bytes(s.dayBytes)} / ${bytes(s.capBytes)} (${bytes(s.capBytes - s.dayBytes)} left)"
        }
        tvBlocked.text = if (s.running) "Blocked connection attempts: ${s.blocked}" else ""

        val pm = packageManager
        val operaInstalled = Targets.OPERA_MINI.any { Targets.isInstalled(pm, it) }
        val mt5Installed = Targets.isInstalled(pm, Targets.MT5)

        tvOpera.text = appBlock(operaInstalled, s.running, s.groups[Group.OPERA])
        tvMt5.text = appBlock(mt5Installed, s.running, s.groups[Group.MT5])

        val all = s.groups.values
        val sUp = all.sumOf { it.sessionUp }; val sDown = all.sumOf { it.sessionDown }
        val tUp = all.sumOf { it.totalUp }; val tDown = all.sumOf { it.totalDown }
        tvUsage.text = "This session:  ↑ ${bytes(sUp)}   ↓ ${bytes(sDown)}\n" +
            "All time:       ↑ ${bytes(tUp)}   ↓ ${bytes(tDown)}"
    }

    private fun appBlock(installed: Boolean, running: Boolean, g: GroupStat?): String {
        if (!installed) return "Not installed"
        val now = System.currentTimeMillis()
        val status = when {
            !running -> "Installed (VPN off)"
            g != null && g.activeFlows > 0 && now - g.lastActive < 15_000 -> "Connected – active"
            g != null && g.activeFlows > 0 -> "Connected – idle"
            else -> "Waiting for connection"
        }
        return "$status\nOpen connections: ${g?.activeFlows ?: 0}\n" +
            "Session ↑ ${bytes(g?.sessionUp ?: 0)}  ↓ ${bytes(g?.sessionDown ?: 0)}\n" +
            "All time ↑ ${bytes(g?.totalUp ?: 0)}  ↓ ${bytes(g?.totalDown ?: 0)}"
    }
}
