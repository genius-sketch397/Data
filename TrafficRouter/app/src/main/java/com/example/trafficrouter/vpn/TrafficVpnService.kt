package com.example.trafficrouter.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.example.trafficrouter.MainActivity
import com.example.trafficrouter.Targets
import com.example.trafficrouter.TrafficMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Per-app VPN: only Opera Mini and MetaTrader 5 are added to the tunnel
 * (addAllowedApplication); everything else on the phone is untouched.
 */
class TrafficVpnService : VpnService(), TunIo {

    companion object {
        const val ACTION_START = "com.example.trafficrouter.START"
        const val ACTION_STOP = "com.example.trafficrouter.STOP"
        private const val CHANNEL = "vpn"
        private const val NOTIF_ID = 1
        private const val IDLE_TCP_MS = 5 * 60_000L          // normal apps
        private const val IDLE_TCP_MT5_MS = 60 * 60_000L     // MT5: keep long-lived sessions
    }

    private var tun: ParcelFileDescriptor? = null
    private var tunOut: FileOutputStream? = null
    @Volatile private var running = false
    @Volatile private var capHit = false
    @Volatile private var lock = false   // "lock data to MT5" mode
    private var reader: Thread? = null
    private val pool = Executors.newCachedThreadPool()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val tcp = ConcurrentHashMap<String, TcpSession>()
    private val udp = ConcurrentHashMap<String, UdpSession>()
    private val uidCache = ConcurrentHashMap<Int, String>()

    // ---------- TunIo ----------
    override fun write(packet: ByteArray) {
        val o = tunOut ?: return
        try { synchronized(o) { o.write(packet) } } catch (_: Exception) {}
    }
    override fun protect(socket: Socket) = super.protect(socket)
    override fun protect(socket: DatagramSocket) = super.protect(socket)
    override fun execute(task: Runnable) { pool.execute(task) }

    // ---------- lifecycle ----------
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopVpn(); stopSelf() }
            else -> startVpn()
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() { stopVpn(); stopSelf() }
    override fun onDestroy() { stopVpn(); pool.shutdownNow(); super.onDestroy() }

    private fun startVpn() {
        if (running) return
        showForeground()

        // IMPORTANT: with an empty allow-list Android would route EVERY app, so refuse.
        TrafficMonitor.loadSettings(applicationContext)
        lock = getSharedPreferences("settings", MODE_PRIVATE).getBoolean("lock", false)
        val targets = if (lock) listOf(Targets.MT5).filter { Targets.isInstalled(packageManager, it) }
                      else Targets.installed(packageManager)
        if (targets.isEmpty()) {
            TrafficMonitor.setRunning(false, if (lock) "MetaTrader 5 is not installed." else "Neither Opera Mini nor MetaTrader 5 is installed.")
            stopSelf(); return
        }
        if (lock && Build.VERSION.SDK_INT < 29) {
            TrafficMonitor.setRunning(false, "Lock mode needs Android 10 or newer (to tell which app owns each connection).")
            stopSelf(); return
        }

        val builder = Builder()
            .setSession("Traffic Router")
            .addAddress("10.8.0.2", 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("8.8.8.8")
            .setMtu(1500)
            .setBlocking(true)
        if (lock) {
            // Capture ALL apps (except this one); non-MT5 traffic is dropped in handleTcp/handleUdp.
            // IPv6 is captured too, otherwise apps could slip around the lock over IPv6.
            builder.addAddress("fd00::2", 128).addRoute("::", 0)
            builder.addDisallowedApplication(packageName)
        } else {
            targets.forEach { builder.addAllowedApplication(it) }
        }

        val pfd = try { builder.establish() } catch (e: Exception) { null }
        if (pfd == null) {
            TrafficMonitor.setRunning(false, "Could not establish the VPN (permission revoked?).")
            stopSelf(); return
        }
        tun = pfd
        tunOut = FileOutputStream(pfd.fileDescriptor)
        running = true
        TrafficMonitor.setRunning(true)

        reader = Thread({ readLoop(FileInputStream(pfd.fileDescriptor)) }, "tun-reader").also { it.start() }

        scope.launch {
            var tick = 0
            while (running) {
                delay(1000)
                tick++
                TrafficMonitor.publish()
                // Daily limit: keep the tunnel UP but drop everything (stopping it would let apps go direct).
                if (TrafficMonitor.overCap()) {
                    if (!capHit) {
                        capHit = true
                        tcp.values.toList().forEach { it.close() }
                        udp.values.toList().forEach { it.close() }
                    }
                } else capHit = false
                if (tick % 15 == 0) TrafficMonitor.commit(applicationContext)
                if (tick % 30 == 0) reapIdle()
            }
        }
    }

    private fun stopVpn() {
        if (!running && tun == null) return
        running = false
        tcp.values.toList().forEach { it.close() }
        udp.values.toList().forEach { it.close() }
        try { tun?.close() } catch (_: Exception) {}
        tun = null; tunOut = null
        TrafficMonitor.commit(applicationContext)
        TrafficMonitor.setRunning(false)
        scope.coroutineContext.let { /* ticker exits on running=false */ }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    // ---------- packet loop ----------
    private fun readLoop(input: FileInputStream) {
        val buf = ByteArray(32767)
        try {
            while (running) {
                val n = input.read(buf)
                if (n < 0) break
                if (n > 20) handlePacket(buf, n)
            }
        } catch (_: Exception) {
        }
        if (running) { stopVpn(); stopSelf() }
    }

    private fun handlePacket(b: ByteArray, n: Int) {
        if ((b[0].toInt() shr 4) != 4) return                 // IPv4 only (IPv6 is dropped)
        val ihl = (b[0].toInt() and 0x0f) * 4
        val total = minOf(PacketUtil.u16(b, 2), n)
        val proto = b[9].toInt() and 0xff
        val src = b.copyOfRange(12, 16)
        val dst = b.copyOfRange(16, 20)
        when (proto) {
            6 -> handleTcp(b, ihl, total, src, dst)
            17 -> handleUdp(b, ihl, total, src, dst)
        }
    }

    private fun handleTcp(b: ByteArray, ihl: Int, total: Int, src: ByteArray, dst: ByteArray) {
        val sp = PacketUtil.u16(b, ihl); val dp = PacketUtil.u16(b, ihl + 2)
        val seq = PacketUtil.u32(b, ihl + 4); val ack = PacketUtil.u32(b, ihl + 8)
        val dataOff = ((b[ihl + 12].toInt() and 0xff) shr 4) * 4
        val flags = b[ihl + 13].toInt() and 0x3f
        val pOff = ihl + dataOff
        val pLen = maxOf(0, total - pOff)
        val key = "${PacketUtil.ipStr(src)}:$sp>${PacketUtil.ipStr(dst)}:$dp"
        val session = tcp[key]

        if (flags and PacketUtil.SYN != 0 && flags and PacketUtil.ACK == 0) {
            if (session != null) return                        // SYN retransmit
            val pkg = packageFor(ownerUid(6, src, sp, dst, dp))
            if (isBlocked(pkg, dp)) {
                TrafficMonitor.blockedOne()
                write(PacketUtil.tcpPacket(dst, src, dp, sp, 0, seq + 1, PacketUtil.RST or PacketUtil.ACK, null, 0, 0))
                return
            }
            val group = Targets.groupFor(pkg)
            val s = TcpSession(src, sp, dst, dp, group, this) { tcp.remove(key) }
            tcp[key] = s
            s.onSyn(seq)
            return
        }
        if (session == null) {
            if (flags and PacketUtil.RST == 0) {                // unknown flow -> reset it
                write(PacketUtil.tcpPacket(dst, src, dp, sp, ack, 0, PacketUtil.RST, null, 0, 0))
            }
            return
        }
        session.onSegment(seq, flags, b, pOff, pLen)
    }

    private fun handleUdp(b: ByteArray, ihl: Int, total: Int, src: ByteArray, dst: ByteArray) {
        val sp = PacketUtil.u16(b, ihl); val dp = PacketUtil.u16(b, ihl + 2)
        val pOff = ihl + 8
        val pLen = minOf(PacketUtil.u16(b, ihl + 4) - 8, total - pOff)
        if (pLen < 0) return
        val key = "${PacketUtil.ipStr(src)}:$sp>${PacketUtil.ipStr(dst)}:$dp"
        val existing = udp[key]
        val session = if (existing != null && !existing.closed) {
            existing
        } else {
            val pkg = packageFor(ownerUid(17, src, sp, dst, dp))
            if (isBlocked(pkg, dp)) { TrafficMonitor.blockedOne(); return }
            val group = Targets.groupFor(pkg)
            val created = try {
                UdpSession(src, sp, dst, dp, group, this) { udp.remove(key) }
            } catch (e: Exception) { return }
            udp[key] = created
            created
        }
        session.send(b, pOff, pLen)
    }

    /** In lock mode only MT5 may connect. DNS (port 53) is allowed for everyone: it is tiny and
     *  Android often performs lookups on an app's behalf under a different uid. */
    private fun isBlocked(pkg: String?, destPort: Int) =
        TrafficMonitor.overCap() || (lock && destPort != 53 && pkg != Targets.MT5)

    // ---------- attribution: which app owns this flow? ----------
    private fun ownerUid(proto: Int, src: ByteArray, sp: Int, dst: ByteArray, dp: Int): Int {
        if (Build.VERSION.SDK_INT < 29) return -1
        return try {
            val cm = getSystemService(ConnectivityManager::class.java)
            cm.getConnectionOwnerUid(
                proto,
                InetSocketAddress(InetAddress.getByAddress(src), sp),
                InetSocketAddress(InetAddress.getByAddress(dst), dp)
            )
        } catch (_: Exception) { -1 }
    }

    private fun packageFor(uid: Int): String? {
        if (uid < 0) return null
        return uidCache.getOrPut(uid) {
            packageManager.getPackagesForUid(uid)
                ?.firstOrNull { it in Targets.ALL }
                ?: packageManager.getPackagesForUid(uid)?.firstOrNull()
                ?: return null
        }
    }

    private fun reapIdle() {
        val now = System.currentTimeMillis()
        tcp.values.forEach {
            val limit = if (it.group == TrafficMonitor.Group.MT5) IDLE_TCP_MT5_MS else IDLE_TCP_MS
            if (now - it.lastActive > limit) it.close()
        }
        udp.values.forEach { if (now - it.lastActive > 120_000) it.close() }
    }

    // ---------- notification ----------
    private fun showForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "VPN status", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, TrafficVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Traffic Router active")
            .setContentText("Routing Opera Mini and MetaTrader 5")
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34)
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(NOTIF_ID, n)
    }
}
