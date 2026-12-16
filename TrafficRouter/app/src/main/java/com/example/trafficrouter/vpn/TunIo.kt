package com.example.trafficrouter.vpn

import java.net.DatagramSocket
import java.net.Socket

/** What sessions need from the service. */
interface TunIo {
    fun write(packet: ByteArray)
    fun protect(socket: Socket): Boolean
    fun protect(socket: DatagramSocket): Boolean
    fun execute(task: Runnable)
}
