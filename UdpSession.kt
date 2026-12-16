package com.example.trafficrouter.vpn

import com.example.trafficrouter.TrafficMonitor
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/** One app UDP flow (DNS, QUIC, ...) relayed over a protected datagram socket. */
class UdpSession(
    private val clientIp: ByteArray, private val clientPort: Int,
    private val serverIp: ByteArray, private val serverPort: Int,
    private val group: TrafficMonitor.Group,
    private val io: TunIo,
    private val onClose: () -> Unit
) {
    @Volatile var lastActive = System.currentTimeMillis()
    @Volatile var closed = false
    private val socket = DatagramSocket()

    init {
        io.protect(socket)
        socket.connect(InetSocketAddress(InetAddress.getByAddress(serverIp), serverPort))
        socket.soTimeout = if (serverPort == 53) 15_000 else 60_000
        TrafficMonitor.flowOpened(group)
        io.execute { receiveLoop() }
    }

    fun send(buf: ByteArray, off: Int, len: Int) {
        lastActive = System.currentTimeMillis()
        try {
            socket.send(DatagramPacket(buf, off, len))
            TrafficMonitor.record(group, len.toLong(), 0)
        } catch (e: Exception) { close() }
    }

    private fun receiveLoop() {
        val buf = ByteArray(65535)
        try {
            while (!closed) {
                val p = DatagramPacket(buf, buf.size)
                socket.receive(p)
                lastActive = System.currentTimeMillis()
                io.write(PacketUtil.udpPacket(serverIp, clientIp, serverPort, clientPort, buf, 0, p.length))
                TrafficMonitor.record(group, 0, p.length.toLong())
            }
        } catch (_: SocketTimeoutException) {
        } catch (_: Exception) {
        }
        close()
    }

    fun close() {
        if (closed) return
        closed = true
        socket.close()
        TrafficMonitor.flowClosed(group)
        onClose()
    }
}
