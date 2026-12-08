package com.example.androidsqm

import java.net.InetAddress

object PacketUtils {
    const val PROTO_TCP = 6
    const val PROTO_UDP = 17

    const val TCP_FIN = 0x01
    const val TCP_SYN = 0x02
    const val TCP_RST = 0x04
    const val TCP_PSH = 0x08
    const val TCP_ACK = 0x10

    data class Ip4Header(
        val ihlBytes: Int,
        val totalLength: Int,
        val protocol: Int,
        val srcIp: Int,
        val dstIp: Int
    ) {
        fun dstInetAddress(): InetAddress {
            return InetAddress.getByAddress(
                byteArrayOf(
                    ((dstIp ushr 24) and 0xFF).toByte(),
                    ((dstIp ushr 16) and 0xFF).toByte(),
                    ((dstIp ushr 8) and 0xFF).toByte(),
                    (dstIp and 0xFF).toByte()
                )
            )
        }
    }

    fun parseIp4Header(buf: ByteArray, length: Int): Ip4Header? {
        if (length < 20) return null
        val version = (buf[0].toInt() ushr 4) and 0x0F
        if (version != 4) return null
        val ihlBytes = (buf[0].toInt() and 0x0F) * 4
        if (ihlBytes < 20 || length < ihlBytes) return null

        val totalLength = readU16(buf, 2).coerceAtMost(length)
        val protocol = buf[9].toInt() and 0xFF
        val srcIp = readI32(buf, 12)
        val dstIp = readI32(buf, 16)
        return Ip4Header(ihlBytes, totalLength, protocol, srcIp, dstIp)
    }

    fun buildUdpPacket(
        srcIp: Int,
        srcPort: Int,
        dstIp: Int,
        dstPort: Int,
        payload: ByteArray,
        payloadLen: Int = payload.size
    ): ByteArray {
        val totalLen = 20 + 8 + payloadLen
        val pkt = ByteArray(totalLen)

        pkt[0] = 0x45
        pkt[1] = 0x00
        writeU16(pkt, 2, totalLen)
        writeU16(pkt, 4, (System.nanoTime() and 0xFFFF).toInt())
        writeU16(pkt, 6, 0x4000)
        pkt[8] = 64
        pkt[9] = PROTO_UDP.toByte()
        writeI32(pkt, 12, srcIp)
        writeI32(pkt, 16, dstIp)
        writeU16(pkt, 10, ipChecksum(pkt, 0, 20))

        writeU16(pkt, 20, srcPort)
        writeU16(pkt, 22, dstPort)
        writeU16(pkt, 24, 8 + payloadLen)
        System.arraycopy(payload, 0, pkt, 28, payloadLen)
        writeU16(pkt, 26, transportChecksum(srcIp, dstIp, PROTO_UDP, pkt, 20, 8 + payloadLen))

        return pkt
    }

    fun buildTcpPacket(
        srcIp: Int,
        srcPort: Int,
        dstIp: Int,
        dstPort: Int,
        seqNum: Long,
        ackNum: Long,
        flags: Int,
        windowSize: Int = 65535,
        mssOption: Int? = null,
        payload: ByteArray? = null,
        payloadLen: Int = payload?.size ?: 0
    ): ByteArray {
        val tcpHeaderLen = if (mssOption != null) 24 else 20
        val totalLen = 20 + tcpHeaderLen + payloadLen
        val pkt = ByteArray(totalLen)

        pkt[0] = 0x45
        pkt[1] = 0x00
        writeU16(pkt, 2, totalLen)
        writeU16(pkt, 4, (System.nanoTime() and 0xFFFF).toInt())
        writeU16(pkt, 6, 0x4000)
        pkt[8] = 64
        pkt[9] = PROTO_TCP.toByte()
        writeI32(pkt, 12, srcIp)
        writeI32(pkt, 16, dstIp)
        writeU16(pkt, 10, ipChecksum(pkt, 0, 20))

        writeU16(pkt, 20, srcPort)
        writeU16(pkt, 22, dstPort)
        writeI32(pkt, 24, seqNum.toInt())
        writeI32(pkt, 28, ackNum.toInt())
        pkt[32] = ((tcpHeaderLen / 4) shl 4).toByte()
        pkt[33] = (flags and 0xFF).toByte()
        writeU16(pkt, 34, windowSize.coerceIn(0, 65535))
        writeU16(pkt, 36, 0)
        writeU16(pkt, 38, 0)

        if (mssOption != null) {
            pkt[40] = 0x02 // Kind: MSS
            pkt[41] = 0x04 // Length: 4
            writeU16(pkt, 42, mssOption)
        }

        if (payload != null && payloadLen > 0) {
            System.arraycopy(payload, 0, pkt, 20 + tcpHeaderLen, payloadLen)
        }
        writeU16(pkt, 36, transportChecksum(srcIp, dstIp, PROTO_TCP, pkt, 20, tcpHeaderLen + payloadLen))

        return pkt
    }

    fun readU16(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
    }

    fun readI32(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 24) or
                ((buf[offset + 1].toInt() and 0xFF) shl 16) or
                ((buf[offset + 2].toInt() and 0xFF) shl 8) or
                (buf[offset + 3].toInt() and 0xFF)
    }

    fun readU32(buf: ByteArray, offset: Int): Long {
        return readI32(buf, offset).toLong() and 0xFFFFFFFFL
    }

    fun writeU16(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 1] = (value and 0xFF).toByte()
    }

    fun writeI32(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 24) and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 3] = (value and 0xFF).toByte()
    }

    private fun ipChecksum(buf: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            sum += readU16(buf, i)
            i += 2
        }
        if (i < end) {
            sum += (buf[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFF).toInt()
    }

    private fun transportChecksum(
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
            sum += readU16(buf, i)
            i += 2
        }
        if (i < end) {
            sum += (buf[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFF).toInt()
    }
}
