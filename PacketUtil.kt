package com.example.trafficrouter.vpn

/** Minimal IPv4 / TCP / UDP packet parsing and building. */
object PacketUtil {
    const val MASK32 = 0xFFFFFFFFL
    const val FIN = 0x01
    const val SYN = 0x02
    const val RST = 0x04
    const val PSH = 0x08
    const val ACK = 0x10
    const val MSS = 1360

    fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)
    fun u32(b: ByteArray, o: Int): Long = (u16(b, o).toLong() shl 16) or u16(b, o + 2).toLong()
    fun put16(b: ByteArray, o: Int, v: Int) { b[o] = (v shr 8).toByte(); b[o + 1] = v.toByte() }
    fun put32(b: ByteArray, o: Int, v: Long) {
        put16(b, o, ((v shr 16) and 0xffff).toInt()); put16(b, o + 2, (v and 0xffff).toInt())
    }

    fun ipStr(ip: ByteArray) = ip.joinToString(".") { (it.toInt() and 0xff).toString() }

    fun checksum(data: ByteArray, off: Int, len: Int): Int {
        var sum = 0L
        var i = off
        val end = off + len
        while (i + 1 < end) { sum += u16(data, i); i += 2 }
        if (i < end) sum += (data[i].toInt() and 0xff) shl 8
        while (sum shr 16 != 0L) sum = (sum and 0xffff) + (sum shr 16)
        return sum.inv().toInt() and 0xffff
    }

    private fun l4Checksum(src: ByteArray, dst: ByteArray, proto: Int, seg: ByteArray, csOff: Int) {
        val p = ByteArray(12 + seg.size)
        System.arraycopy(src, 0, p, 0, 4)
        System.arraycopy(dst, 0, p, 4, 4)
        p[9] = proto.toByte()
        put16(p, 10, seg.size)
        System.arraycopy(seg, 0, p, 12, seg.size)
        var cs = checksum(p, 0, p.size)
        if (proto == 17 && cs == 0) cs = 0xffff
        put16(seg, csOff, cs)
    }

    private fun wrapIp(src: ByteArray, dst: ByteArray, proto: Int, l4: ByteArray): ByteArray {
        val total = 20 + l4.size
        val pkt = ByteArray(total)
        pkt[0] = 0x45
        put16(pkt, 2, total)
        put16(pkt, 6, 0x4000) // DF
        pkt[8] = 64
        pkt[9] = proto.toByte()
        System.arraycopy(src, 0, pkt, 12, 4)
        System.arraycopy(dst, 0, pkt, 16, 4)
        put16(pkt, 10, checksum(pkt, 0, 20))
        System.arraycopy(l4, 0, pkt, 20, l4.size)
        return pkt
    }

    fun tcpPacket(
        src: ByteArray, dst: ByteArray, sp: Int, dp: Int,
        seq: Long, ack: Long, flags: Int,
        payload: ByteArray?, pOff: Int, pLen: Int, withMss: Boolean = false
    ): ByteArray {
        val hdr = if (withMss) 24 else 20
        val seg = ByteArray(hdr + pLen)
        put16(seg, 0, sp); put16(seg, 2, dp)
        put32(seg, 4, seq and MASK32); put32(seg, 8, ack and MASK32)
        seg[12] = ((hdr / 4) shl 4).toByte()
        seg[13] = flags.toByte()
        put16(seg, 14, 65535)
        if (withMss) { seg[20] = 2; seg[21] = 4; put16(seg, 22, MSS) }
        if (payload != null && pLen > 0) System.arraycopy(payload, pOff, seg, hdr, pLen)
        l4Checksum(src, dst, 6, seg, 16)
        return wrapIp(src, dst, 6, seg)
    }

    fun udpPacket(
        src: ByteArray, dst: ByteArray, sp: Int, dp: Int,
        payload: ByteArray, pOff: Int, pLen: Int
    ): ByteArray {
        val seg = ByteArray(8 + pLen)
        put16(seg, 0, sp); put16(seg, 2, dp); put16(seg, 4, seg.size)
        System.arraycopy(payload, pOff, seg, 8, pLen)
        l4Checksum(src, dst, 17, seg, 6)
        return wrapIp(src, dst, 17, seg)
    }
}
