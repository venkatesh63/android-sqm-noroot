package com.venkatesh.androidsqm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.random.Random

class SqmVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.venkatesh.androidsqm.START"
        const val ACTION_STOP = "com.venkatesh.androidsqm.STOP"
        const val ACTION_UPDATE = "com.venkatesh.androidsqm.UPDATE"

        private const val CHANNEL_ID = "android_sqm_channel"
        private const val NOTIF_ID = 1001
        private const val TUN_MTU = 1500
        private const val MAX_TCP_SEGMENT = 1360

        @Volatile var isRunning: Boolean = false
            private set

        @Volatile private var activeInstance: SqmVpnService? = null

        private var prevDlBytes = 0L
        private var prevUlBytes = 0L
        private var prevSampleNs = System.nanoTime()

        fun sampleTelemetry(): SqmTelemetry {
            val svc = activeInstance
            val ing = svc?.ingressShaper
            val egr = svc?.egressShaper
            if (!isRunning || svc == null || ing == null || egr == null) {
                return SqmTelemetry(isRunning = false)
            }

            val now = System.nanoTime()
            val dt = max(0.05, (now - prevSampleNs) / 1_000_000_000.0)
            prevSampleNs = now

            val curDl = ing.getTotalBytesSent()
            val curUl = egr.getTotalBytesSent()

            val dlMbps = max(0.0, ((curDl - prevDlBytes) * 8.0) / (dt * 1_000_000.0))
            val ulMbps = max(0.0, ((curUl - prevUlBytes) * 8.0) / (dt * 1_000_000.0))

            prevDlBytes = curDl
            prevUlBytes = curUl

            return SqmTelemetry(
                isRunning = true,
                downloadMbps = dlMbps,
                uploadMbps = ulMbps,
                downloadSojournMs = ing.getLastSojournMs(),
                uploadSojournMs = egr.getLastSojournMs(),
                downloadQueueDepth = ing.getQueueDepth(),
                uploadQueueDepth = egr.getQueueDepth(),
                activeFlows = ing.getActiveFlows() + egr.getActiveFlows(),
                totalDropped = ing.getTotalDropped() + egr.getTotalDropped(),
                priorityPackets = ing.getPriorityPackets() + egr.getPriorityPackets(),
                statusText = "Active — FQ-CoDel + Game Priority shaping on-device"
            )
        }
    }

    private data class FlowKey(
        val protocol: Int,
        val srcIp: Int,
        val srcPort: Int,
        val dstIp: Int,
        val dstPort: Int
    ) {
        fun flowHash(): Int =
            (protocol * 31 + srcIp) * 31 + (srcPort shl 16 or dstPort) xor dstIp
    }

    private class UdpSession(
        val key: FlowKey,
        val channel: DatagramChannel,
        val isInteractive: Boolean,
        @Volatile var lastActiveMs: Long = System.currentTimeMillis()
    )

    private class TcpSession(
        val key: FlowKey,
        val channel: SocketChannel,
        val isInteractive: Boolean,
        var clientNextSeq: Long,
        var serverSeq: Long,
        @Volatile var connected: Boolean = false,
        @Volatile var closed: Boolean = false,
        @Volatile var lastActiveMs: Long = System.currentTimeMillis()
    )

    private var tunInterface: ParcelFileDescriptor? = null
    private var tunOut: FileOutputStream? = null
    private val tunWriteLock = Any()

    private var ingressShaper: FqCodelShaper? = null
    private var egressShaper: FqCodelShaper? = null
    private var selector: Selector? = null

    private val udpSessions = ConcurrentHashMap<FlowKey, UdpSession>()
    private val tcpSessions = ConcurrentHashMap<FlowKey, TcpSession>()
    private val priorityCounter = AtomicLong(0L)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpnEngine()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                val cfg = SqmConfig.load(this)
                ingressShaper?.updateParameters(cfg.downloadMbps, cfg.targetMs, cfg.intervalMs, cfg.gamePriority)
                egressShaper?.updateParameters(cfg.uploadMbps, cfg.targetMs, cfg.intervalMs, cfg.gamePriority)
                return START_STICKY
            }
            else -> {
                if (!isRunning) {
                    startVpnEngine()
                }
                return START_STICKY
            }
        }
    }

    private fun startVpnEngine() {
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("Shaping device traffic (FQ-CoDel Active)"))

        val cfg = SqmConfig.load(this)

        val builder = Builder()
            .setSession("AndroidSQM")
            .setMtu(TUN_MTU)
            .addAddress("10.215.0.1", 30)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("1.1.1.1")
            .addDnsServer("8.8.8.8")

        try {
            builder.addDisallowedApplication(packageName)
        } catch (_: Throwable) {
        }

        val pfd = builder.establish() ?: run {
            stopSelf()
            return
        }

        tunInterface = pfd
        tunOut = FileOutputStream(pfd.fileDescriptor)
        selector = Selector.open()

        ingressShaper = FqCodelShaper(true, cfg.downloadMbps, cfg.targetMs, cfg.intervalMs, cfg.gamePriority)
        egressShaper = FqCodelShaper(false, cfg.uploadMbps, cfg.targetMs, cfg.intervalMs, cfg.gamePriority)

        prevDlBytes = 0L
        prevUlBytes = 0L
        prevSampleNs = System.nanoTime()

        activeInstance = this
        isRunning = true

        Thread({ ingressShaper?.runLoop() }, "SQM-Ingress").apply {
            priority = Thread.MAX_PRIORITY - 1
            isDaemon = true
            start()
        }

        Thread({ egressShaper?.runLoop() }, "SQM-Egress").apply {
            priority = Thread.MAX_PRIORITY - 1
            isDaemon = true
            start()
        }

        Thread({ runSelectorLoop() }, "SQM-Selector").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }

        Thread({ runTunReadLoop(pfd) }, "SQM-TunReader").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
            start()
        }
    }

    private fun writeToTun(packet: ByteArray) {
        val out = tunOut ?: return
        synchronized(tunWriteLock) {
            try {
                out.write(packet)
            } catch (_: Throwable) {
            }
        }
    }

    private fun runTunReadLoop(pfd: ParcelFileDescriptor) {
        val input = FileInputStream(pfd.fileDescriptor)
        val buffer = ByteArray(TUN_MTU + 64)

        while (isRunning) {
            val len = try {
                input.read(buffer)
            } catch (_: Throwable) {
                break
            }
            if (len <= 0) continue

            val version = PacketUtils.getIpVersion(buffer, len)
            if (version != 4 || len < 20) continue

            val ihl = PacketUtils.getIpv4HeaderLength(buffer)
            if (ihl < 20 || len < ihl) continue

            val proto = PacketUtils.getIpv4Protocol(buffer)
            val srcIp = PacketUtils.getIpv4Src(buffer)
            val dstIp = PacketUtils.getIpv4Dst(buffer)

            when (proto) {
                PacketUtils.PROTO_UDP -> handleOutboundUdp(buffer, len, ihl, srcIp, dstIp)
                PacketUtils.PROTO_TCP -> handleOutboundTcp(buffer, len, ihl, srcIp, dstIp)
            }
        }
    }

    private fun handleOutboundUdp(buf: ByteArray, len: Int, ihl: Int, srcIp: Int, dstIp: Int) {
        if (len < ihl + 8) return
        val srcPort = PacketUtils.getUShort(buf, ihl)
        val dstPort = PacketUtils.getUShort(buf, ihl + 2)
        val udpLen = PacketUtils.getUShort(buf, ihl + 4)
        val payloadOffset = ihl + 8
        val payloadLen = (udpLen - 8).coerceIn(0, len - payloadOffset)

        val key = FlowKey(PacketUtils.PROTO_UDP, srcIp, srcPort, dstIp, dstPort)
        // DNS (53) and small game/VoIP datagrams (< 220 B, e.g. Clash Royale) get interactive priority
        val isInteractive = dstPort == 53 || payloadLen <= 220

        val session = udpSessions.computeIfAbsent(key) {
            createUdpSession(key, isInteractive)
        } ?: return

        session.lastActiveMs = System.currentTimeMillis()
        val copy = ByteArray(payloadLen)
        if (payloadLen > 0) {
            System.arraycopy(buf, payloadOffset, copy, 0, payloadLen)
        }

        egressShaper?.enqueue(key.flowHash(), payloadLen + 28, isInteractive) {
            try {
                if (session.channel.isOpen) {
                    session.channel.write(ByteBuffer.wrap(copy))
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun createUdpSession(key: FlowKey, isInteractive: Boolean): UdpSession? {
        return try {
            val ch = DatagramChannel.open()
            ch.configureBlocking(false)
            if (!protect(ch.socket())) {
                ch.close()
                return null
            }
            val dstAddr = InetAddress.getByAddress(PacketUtils.ipIntToBytes(key.dstIp))
            ch.connect(InetSocketAddress(dstAddr, key.dstPort))

            val session = UdpSession(key, ch, isInteractive)
            val sel = selector ?: return null
            synchronized(sel) {
                sel.wakeup()
                ch.register(sel, SelectionKey.OP_READ, session)
            }
            session
        } catch (_: Throwable) {
            null
        }
    }

    private fun handleOutboundTcp(buf: ByteArray, len: Int, ihl: Int, srcIp: Int, dstIp: Int) {
        if (len < ihl + 20) return
        val srcPort = PacketUtils.getUShort(buf, ihl)
        val dstPort = PacketUtils.getUShort(buf, ihl + 2)
        val seq = PacketUtils.getUInt(buf, ihl + 4)
        val ack = PacketUtils.getUInt(buf, ihl + 8)
        val dataOffset = ((buf[ihl + 12].toInt() ushr 4) and 0x0F) * 4
        val flags = buf[ihl + 13].toInt() and 0xFF
        val payloadOffset = ihl + dataOffset
        val payloadLen = (len - payloadOffset).coerceAtLeast(0)

        val key = FlowKey(PacketUtils.PROTO_TCP, srcIp, srcPort, dstIp, dstPort)

        if ((flags and PacketUtils.TCP_RST) != 0) {
            closeTcpSession(key, sendRst = false)
            return
        }

        if ((flags and PacketUtils.TCP_SYN) != 0 && (flags and PacketUtils.TCP_ACK) == 0) {
            closeTcpSession(key, sendRst = false)
            // Game control connections (Clash Royale TCP 9339) and small interactive flows get priority
            val isInteractive = dstPort == 9339 || dstPort == 53
            createTcpSession(key, seq, isInteractive)
            return
        }

        val session = tcpSessions[key] ?: return
        session.lastActiveMs = System.currentTimeMillis()

        if ((flags and PacketUtils.TCP_FIN) != 0) {
            session.clientNextSeq = (seq + payloadLen + 1) and 0xFFFFFFFFL
            val finAck = PacketUtils.buildIpv4TcpPacket(
                srcIp = key.dstIp,
                srcPort = key.dstPort,
                dstIp = key.srcIp,
                dstPort = key.srcPort,
                seqNum = session.serverSeq,
                ackNum = session.clientNextSeq,
                flags = PacketUtils.TCP_FIN or PacketUtils.TCP_ACK,
                windowSize = 65535
            )
            writeToTun(finAck)
            closeTcpSession(key, sendRst = false)
            return
        }

        if (payloadLen > 0) {
            if (seq == session.clientNextSeq) {
                session.clientNextSeq = (seq + payloadLen) and 0xFFFFFFFFL
                val copy = ByteArray(payloadLen)
                System.arraycopy(buf, payloadOffset, copy, 0, payloadLen)

                // Acknowledge receipt to local Android TCP stack immediately
                val ackPkt = PacketUtils.buildIpv4TcpPacket(
                    srcIp = key.dstIp,
                    srcPort = key.dstPort,
                    dstIp = key.srcIp,
                    dstPort = key.srcPort,
                    seqNum = session.serverSeq,
                    ackNum = session.clientNextSeq,
                    flags = PacketUtils.TCP_ACK,
                    windowSize = if (ingressShaper?.canAcceptIngress() == true) 65535 else 8192
                )
                writeToTun(ackPkt)

                val interactiveSegment = session.isInteractive || payloadLen <= 180
                egressShaper?.enqueue(key.flowHash(), payloadLen + 40, interactiveSegment) {
                    try {
                        if (session.channel.isOpen && session.connected) {
                            val bb = ByteBuffer.wrap(copy)
                            while (bb.hasRemaining()) {
                                val written = session.channel.write(bb)
                                if (written <= 0) break
                            }
                        }
                    } catch (_: Throwable) {
                        closeTcpSession(key, sendRst = true)
                    }
                }
            } else {
                // Duplicate/out-of-order segment: send duplicate ACK
                val dupAck = PacketUtils.buildIpv4TcpPacket(
                    srcIp = key.dstIp,
                    srcPort = key.dstPort,
                    dstIp = key.srcIp,
                    dstPort = key.srcPort,
                    seqNum = session.serverSeq,
                    ackNum = session.clientNextSeq,
                    flags = PacketUtils.TCP_ACK,
                    windowSize = 65535
                )
                writeToTun(dupAck)
            }
        }
    }

    private fun createTcpSession(key: FlowKey, clientIsn: Long, isInteractive: Boolean) {
        try {
            val ch = SocketChannel.open()
            ch.configureBlocking(false)
            ch.socket().tcpNoDelay = true
            if (!protect(ch.socket())) {
                ch.close()
                return
            }

            val dstAddr = InetAddress.getByAddress(PacketUtils.ipIntToBytes(key.dstIp))
            val serverIsn = Random.nextInt(100_000, 0x70000000).toLong()
            val session = TcpSession(
                key = key,
                channel = ch,
                isInteractive = isInteractive,
                clientNextSeq = (clientIsn + 1) and 0xFFFFFFFFL,
                serverSeq = serverIsn
            )

            tcpSessions[key] = session
            val immediatelyConnected = ch.connect(InetSocketAddress(dstAddr, key.dstPort))
            val sel = selector ?: return
            synchronized(sel) {
                sel.wakeup()
                if (immediatelyConnected) {
                    onTcpConnected(session, sel)
                } else {
                    ch.register(sel, SelectionKey.OP_CONNECT, session)
                }
            }
        } catch (_: Throwable) {
            tcpSessions.remove(key)
        }
    }

    private fun onTcpConnected(session: TcpSession, sel: Selector) {
        session.connected = true
        val synAck = PacketUtils.buildIpv4TcpPacket(
            srcIp = session.key.dstIp,
            srcPort = session.key.dstPort,
            dstIp = session.key.srcIp,
            dstPort = session.key.srcPort,
            seqNum = session.serverSeq,
            ackNum = session.clientNextSeq,
            flags = PacketUtils.TCP_SYN or PacketUtils.TCP_ACK,
            windowSize = 65535,
            mssOption = MAX_TCP_SEGMENT
        )
        session.serverSeq = (session.serverSeq + 1) and 0xFFFFFFFFL
        writeToTun(synAck)
        session.channel.register(sel, SelectionKey.OP_READ, session)
    }

    private fun closeTcpSession(key: FlowKey, sendRst: Boolean) {
        val session = tcpSessions.remove(key) ?: return
        if (session.closed) return
        session.closed = true
        try {
            session.channel.close()
        } catch (_: Throwable) {
        }
        if (sendRst) {
            val rst = PacketUtils.buildIpv4TcpPacket(
                srcIp = key.dstIp,
                srcPort = key.dstPort,
                dstIp = key.srcIp,
                dstPort = key.srcPort,
                seqNum = session.serverSeq,
                ackNum = session.clientNextSeq,
                flags = PacketUtils.TCP_RST or PacketUtils.TCP_ACK,
                windowSize = 0
            )
            writeToTun(rst)
        }
    }

    private fun runSelectorLoop() {
        val sel = selector ?: return
        val rxBuf = ByteBuffer.allocate(MAX_TCP_SEGMENT)
        var lastCleanupMs = System.currentTimeMillis()

        while (isRunning) {
            try {
                val ready = sel.select(25L)
                if (ready > 0) {
                    val iter = sel.selectedKeys().iterator()
                    while (iter.hasNext()) {
                        val sk = iter.next()
                        iter.remove()
                        if (!sk.isValid) continue

                        when (val att = sk.attachment()) {
                            is UdpSession -> handleInboundUdp(sk, att, rxBuf)
                            is TcpSession -> handleInboundTcp(sk, att, sel, rxBuf)
                        }
                    }
                }

                val now = System.currentTimeMillis()
                if (now - lastCleanupMs > 10_000L) {
                    lastCleanupMs = now
                    cleanupStaleSessions(now)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun handleInboundUdp(sk: SelectionKey, session: UdpSession, rxBuf: ByteBuffer) {
        if (!sk.isReadable) return
        rxBuf.clear()
        val n = try {
            session.channel.read(rxBuf)
        } catch (_: Throwable) {
            udpSessions.remove(session.key)
            try { session.channel.close() } catch (_: Throwable) {}
            return
        }
        if (n <= 0) return

        session.lastActiveMs = System.currentTimeMillis()
        val payload = ByteArray(n)
        rxBuf.flip()
        rxBuf.get(payload)

        val isInteractive = session.isInteractive || n <= 220
        val ipPacket = PacketUtils.buildIpv4UdpPacket(
            srcIp = session.key.dstIp,
            srcPort = session.key.dstPort,
            dstIp = session.key.srcIp,
            dstPort = session.key.srcPort,
            payload = payload,
            payloadOffset = 0,
            payloadLen = n
        )

        ingressShaper?.enqueue(session.key.flowHash(), ipPacket.size, isInteractive) {
            writeToTun(ipPacket)
        }
    }

    private fun handleInboundTcp(sk: SelectionKey, session: TcpSession, sel: Selector, rxBuf: ByteBuffer) {
        try {
            if (sk.isConnectable) {
                if (session.channel.finishConnect()) {
                    onTcpConnected(session, sel)
                }
                return
            }

            if (sk.isReadable) {
                // Backpressure: if ingress FQ-CoDel queue is full, pause reading briefly so TCP throttles smoothly
                if (ingressShaper?.canAcceptIngress() == false) {
                    Thread.sleep(2L)
                    return
                }

                rxBuf.clear()
                val n = session.channel.read(rxBuf)
                if (n < 0) {
                    val finPkt = PacketUtils.buildIpv4TcpPacket(
                        srcIp = session.key.dstIp,
                        srcPort = session.key.dstPort,
                        dstIp = session.key.srcIp,
                        dstPort = session.key.srcPort,
                        seqNum = session.serverSeq,
                        ackNum = session.clientNextSeq,
                        flags = PacketUtils.TCP_FIN or PacketUtils.TCP_ACK,
                        windowSize = 65535
                    )
                    writeToTun(finPkt)
                    closeTcpSession(session.key, sendRst = false)
                    return
                }
                if (n == 0) return

                session.lastActiveMs = System.currentTimeMillis()
                val chunk = ByteArray(n)
                rxBuf.flip()
                rxBuf.get(chunk)

                val seqForSegment = session.serverSeq
                session.serverSeq = (session.serverSeq + n) and 0xFFFFFFFFL

                val isInteractive = session.isInteractive || n <= 180
                val ipPacket = PacketUtils.buildIpv4TcpPacket(
                    srcIp = session.key.dstIp,
                    srcPort = session.key.dstPort,
                    dstIp = session.key.srcIp,
                    dstPort = session.key.srcPort,
                    seqNum = seqForSegment,
                    ackNum = session.clientNextSeq,
                    flags = PacketUtils.TCP_PSH or PacketUtils.TCP_ACK,
                    windowSize = 65535,
                    payload = chunk,
                    payloadOffset = 0,
                    payloadLen = n
                )

                ingressShaper?.enqueue(session.key.flowHash(), ipPacket.size, isInteractive) {
                    writeToTun(ipPacket)
                }
            }
        } catch (_: Throwable) {
            closeTcpSession(session.key, sendRst = true)
        }
    }

    private fun cleanupStaleSessions(nowMs: Long) {
        val udpIter = udpSessions.entries.iterator()
        while (udpIter.hasNext()) {
            val e = udpIter.next()
            if (nowMs - e.value.lastActiveMs > 45_000L) {
                udpIter.remove()
                try { e.value.channel.close() } catch (_: Throwable) {}
            }
        }

        val tcpIter = tcpSessions.entries.iterator()
        while (tcpIter.hasNext()) {
            val e = tcpIter.next()
            if (nowMs - e.value.lastActiveMs > 60_000L) {
                tcpIter.remove()
                try { e.value.channel.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun stopVpnEngine() {
        isRunning = false
        activeInstance = null

        ingressShaper?.stop()
        egressShaper?.stop()

        udpSessions.values.forEach { try { it.channel.close() } catch (_: Throwable) {} }
        udpSessions.clear()

        tcpSessions.values.forEach { try { it.channel.close() } catch (_: Throwable) {} }
        tcpSessions.clear()

        try { selector?.close() } catch (_: Throwable) {}
        selector = null

        try { tunOut?.close() } catch (_: Throwable) {}
        tunOut = null

        try { tunInterface?.close() } catch (_: Throwable) {}
        tunInterface = null

        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onRevoke() {
        stopVpnEngine()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpnEngine()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "AndroidSQM Traffic Shaper",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Active FQ-CoDel bufferbloat & gaming latency protection"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SqmVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("AndroidSQM Active")
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop SQM", stopIntent)
            .setOngoing(true)
            .build()
    }
}
