package com.venkatesh.androidsqm

import java.nio.ByteBuffer

object PacketUtils {
    const val PROTO_ICMP = 1
    const val PROTO_TCP = 6
    const val PROTO_UDP = 17

    const val TCP_FIN = 0x01
    const val TCP_SYN = 0x02
    const val TCP_RST = 0x04
    const val TCP_PSH = 0x08
    const val TCP_ACK = 0x10

    fun getIpVersion(buf: ByteArray, len: Int): Int {
        if (len < 1) return 0
        return (buf[0].toInt() ushr 4) and 0x0F
    }

    fun getIpv4HeaderLength(buf: ByteArray): Int = (buf[0].toInt() and 0x0F) * 4

    fun getIpv4Protocol(buf: ByteArray): Int = buf[9].toInt() and 0xFF

    fun getIpv4Src(buf: ByteArray): Int =
        ((buf[12].toInt() and 0xFF) shl 24) or
        ((buf[13].toInt() and 0xFF) shl 16) or
        ((buf[14].toInt() and 0xFF) shl 8) or
        (buf[15].toInt() and 0xFF)

    fun getIpv4Dst(buf: ByteArray): Int =
        ((buf[16].toInt() and 0xFF) shl 24) or
        ((buf[17].toInt() and 0xFF) shl 16) or
        ((buf[18].toInt() and 0xFF) shl 8) or
        (buf[19].toInt() and 0xFF)

    fun ipIntToBytes(ip: Int): ByteArray = byteArrayOf(
        ((ip ushr 24) and 0xFF).toByte(),
        ((ip ushr 16) and 0xFF).toByte(),
        ((ip ushr 8) and 0xFF).toByte(),
        (ip and 0xFF).toByte()
    )

    fun getUShort(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    fun getUInt(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFF) shl 24) or
        ((buf[offset + 1].toLong() and 0xFF) shl 16) or
        ((buf[offset + 2].toLong() and 0xFF) shl 8) or
        (buf[offset + 3].toLong() and 0xFF)

    fun buildIpv4UdpPacket(
        srcIp: Int,
        srcPort: Int,
        dstIp: Int,
        dstPort: Int,
        payload: ByteArray,
        payloadOffset: Int,
        payloadLen: Int
    ): ByteArray {
        val totalLen = 20 + 8 + payloadLen
        val pkt = ByteArray(totalLen)
        val bb = ByteBuffer.wrap(pkt)

        // IPv4 Header
        bb.put(0x45.toByte())
        bb.put(0x00.toByte())
        bb.putShort(totalLen.toShort())
        bb.putShort(0.toShort())
        bb.putShort(0x4000.toShort()) // DF
        bb.put(64.toByte())
        bb.put(PROTO_UDP.toByte())
        bb.putShort(0.toShort()) // checksum placeholder
        bb.putInt(srcIp)
        bb.putInt(dstIp)

        // UDP Header
        bb.putShort(srcPort.toShort())
        bb.putShort(dstPort.toShort())
        bb.putShort((8 + payloadLen).toShort())
        bb.putShort(0.toShort()) // checksum placeholder

        if (payloadLen > 0) {
            System.arraycopy(payload, payloadOffset, pkt, 28, payloadLen)
        }

        val ipSum = computeIpChecksum(pkt, 0, 20)
        pkt[10] = ((ipSum ushr 8) and 0xFF).toByte()
        pkt[11] = (ipSum and 0xFF).toByte()

        val udpSum = computeTransportChecksum(srcIp, dstIp, PROTO_UDP, pkt, 20, 8 + payloadLen)
        val finalUdpSum = if (udpSum == 0) 0xFFFF else udpSum
        pkt[26] = ((finalUdpSum ushr 8) and 0xFF).toByte()
        pkt[27] = (finalUdpSum and 0xFF).toByte()

        return pkt
    }

    fun buildIpv4TcpPacket(
        srcIp: Int,
        srcPort: Int,
        dstIp: Int,
        dstPort: Int,
        seqNum: Long,
        ackNum: Long,
        flags: Int,
        windowSize: Int,
        payload: ByteArray? = null,
        payloadOffset: Int = 0,
        payloadLen: Int = 0,
        mssOption: Int? = null
    ): ByteArray {
        val optLen = if (mssOption != null) 4 else 0
        val tcpHeaderLen = 20 + optLen
        val totalLen = 20 + tcpHeaderLen + payloadLen
        val pkt = ByteArray(totalLen)
        val bb = ByteBuffer.wrap(pkt)

        // IPv4 Header
        bb.put(0x45.toByte())
        bb.put(0x00.toByte())
        bb.putShort(totalLen.toShort())
        bb.putShort(0.toShort())
        bb.putShort(0x4000.toShort())
        bb.put(64.toByte())
        bb.put(PROTO_TCP.toByte())
        bb.putShort(0.toShort())
        bb.putInt(srcIp)
        bb.putInt(dstIp)

        // TCP Header
        bb.putShort(srcPort.toShort())
        bb.putShort(dstPort.toShort())
        bb.putInt(seqNum.toInt())
        bb.putInt(ackNum.toInt())
        val dataOffsetByte = ((tcpHeaderLen / 4) shl 4).toByte()
        bb.put(dataOffsetByte)
        bb.put(flags.toByte())
        bb.putShort(windowSize.coerceIn(0, 65535).toShort())
        bb.putShort(0.toShort()) // checksum placeholder
        bb.putShort(0.toShort()) // urgent pointer

        if (mssOption != null) {
            bb.put(0x02.toByte()) // Kind = MSS
            bb.put(0x04.toByte()) // Length = 4
            bb.putShort(mssOption.toShort())
        }

        if (payload != null && payloadLen > 0) {
            System.arraycopy(payload, payloadOffset, pkt, 20 + tcpHeaderLen, payloadLen)
        }

        val ipSum = computeIpChecksum(pkt, 0, 20)
        pkt[10] = ((ipSum ushr 8) and 0xFF).toByte()
        pkt[11] = (ipSum and 0xFF).toByte()

        val tcpSum = computeTransportChecksum(srcIp, dstIp, PROTO_TCP, pkt, 20, tcpHeaderLen + payloadLen)
        pkt[36] = ((tcpSum ushr 8) and 0xFF).toByte()
        pkt[37] = (tcpSum and 0xFF).toByte()

        return pkt
    }

    private fun computeIpChecksum(buf: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) {
            sum += (buf[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    private fun computeTransportChecksum(
        srcIp: Int,
        dstIp: Int,
        protocol: Int,
        buf: ByteArray,
        offset: Int,
        length: Int
    ): Int {
        var sum = 0L
        sum += (srcIp ushr 16) and 0xFFFF
        sum += srcIp and 0xFFFF
        sum += (dstIp ushr 16) and 0xFFFF
        sum += dstIp and 0xFFFF
        sum += protocol and 0xFF
        sum += length and 0xFFFF

        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) {
            sum += (buf[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }
}
