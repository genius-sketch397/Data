package com.example.trafficrouter.vpn

import com.example.trafficrouter.TrafficMonitor
import com.example.trafficrouter.vpn.PacketUtil.ACK
import com.example.trafficrouter.vpn.PacketUtil.FIN
import com.example.trafficrouter.vpn.PacketUtil.MASK32
import com.example.trafficrouter.vpn.PacketUtil.PSH
import com.example.trafficrouter.vpn.PacketUtil.RST
import com.example.trafficrouter.vpn.PacketUtil.SYN
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.random.Random

/**
 * One app TCP connection. The app talks TCP to the tun device; we terminate that
 * connection here and relay the payload over a real (protected) socket.
 * Simplified: no retransmit/congestion handling, because the tun link is lossless.
 */
class TcpSession(
    private val clientIp: ByteArray, private val clientPort: Int,
    private val serverIp: ByteArray, private val serverPort: Int,
    val group: TrafficMonitor.Group,
    private val io: TunIo,
    private val onClose: () -> Unit
) {
    @Volatile var lastActive = System.currentTimeMillis()
    @Volatile var closed = false

    private val lock = Any()
    @Volatile private var socket: Socket? = null
    private var rcvNext = 0L
    private var sndNext = Random.nextLong(0, 0x7fffffffL)
    private var opened = false
    private var finSent = false
    private var clientFin = false

    fun onSyn(clientSeq: Long) {
        rcvNext = (clientSeq + 1) and MASK32
        io.execute { connect() }
    }

    private fun connect() {
        try {
            val s = Socket()
            io.protect(s)               // keep our own sockets OUT of the tunnel
            s.tcpNoDelay = true         // low latency: matters for MT5 order flow
            s.keepAlive = true          // keeps long-lived MT5 sessions alive
            s.connect(InetSocketAddress(InetAddress.getByAddress(serverIp), serverPort), 10_000)
            socket = s
            synchronized(lock) {
                send(SYN or ACK, null, 0, 0, true)
                sndNext = (sndNext + 1) and MASK32
            }
            opened = true
            TrafficMonitor.flowOpened(group)
            pump(s)
        } catch (e: Exception) {
            if (!opened) synchronized(lock) { send(RST or ACK, null, 0, 0) }
            close()
        }
    }

    /** server -> app */
    private fun pump(s: Socket) {
        val buf = ByteArray(PacketUtil.MSS)
        try {
            val input = s.getInputStream()
            while (!closed) {
                val n = input.read(buf)
                if (n < 0) break
                synchronized(lock) {
                    send(PSH or ACK, buf, 0, n)
                    sndNext = (sndNext + n) and MASK32
                }
                lastActive = System.currentTimeMillis()
                TrafficMonitor.record(group, 0, n.toLong())
            }
        } catch (_: Exception) {
        }
        if (closed) return
        synchronized(lock) {
            if (!finSent) {
                finSent = true
                send(FIN or ACK, null, 0, 0)
                sndNext = (sndNext + 1) and MASK32
            }
            if (clientFin) close()
        }
    }

    /** app -> server (called from the single tun reader thread) */
    fun onSegment(seq: Long, flags: Int, buf: ByteArray, off: Int, len: Int) {
        lastActive = System.currentTimeMillis()
        if (flags and RST != 0) { close(); return }

        if (len > 0) {
            if (seq == rcvNext) {
                try {
                    socket?.getOutputStream()?.write(buf, off, len)
                } catch (e: Exception) { close(); return }
                synchronized(lock) { rcvNext = (rcvNext + len) and MASK32; send(ACK, null, 0, 0) }
                TrafficMonitor.record(group, len.toLong(), 0)
            } else {
                synchronized(lock) { send(ACK, null, 0, 0) }
            }
        }
        if (flags and FIN != 0 && ((seq + len) and MASK32) == rcvNext) {
            synchronized(lock) {
                rcvNext = (rcvNext + 1) and MASK32
                clientFin = true
                send(ACK, null, 0, 0)
                try { socket?.shutdownOutput() } catch (_: Exception) {}
                if (finSent) close()
            }
        }
    }

    private fun send(flags: Int, p: ByteArray?, off: Int, len: Int, mss: Boolean = false) {
        io.write(
            PacketUtil.tcpPacket(serverIp, clientIp, serverPort, clientPort, sndNext, rcvNext, flags, p, off, len, mss)
        )
    }

    fun close() {
        if (closed) return
        closed = true
        try { socket?.close() } catch (_: Exception) {}
        if (opened) TrafficMonitor.flowClosed(group)
        onClose()
    }
}
