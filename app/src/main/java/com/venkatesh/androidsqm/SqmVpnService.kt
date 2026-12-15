package com.venkatesh.androidsqm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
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
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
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
        private const val MAX_TCP_OUTBOUND_BUFFER = 65535
        private const val MAX_PENDING_INGRESS_FRAMES = 24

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
                tcpSessions = svc.tcpSessions.size,
                udpSessions = svc.udpSessions.size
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
            ((protocol * 31 + srcIp) * 31 + (srcPort shl 16 or dstPort)) xor dstIp
    }

    private class UdpSession(
        val key: FlowKey,
        val channel: DatagramChannel,
        val isInteractive: Boolean,
        @Volatile var lastActiveMs: Long = System.currentTimeMillis()
    )

    private class UnackedSegment(
        val endSeq: Long,
        val packet: ByteArray,
        var lastSentMs: Long
    )

    private class TcpSession(
        val key: FlowKey,
        val channel: SocketChannel,
        val isInteractive: Boolean,
        var clientNextSeq: Long,
        var serverSeq: Long,
        var clientAckedSeq: Long,
        var clientWindow: Int = 65535
    ) {
        val stateLock = Any()
        val outboundQueue = ArrayDeque<ByteBuffer>()
        var outboundBufferedBytes: Int = 0
        var egressAllowedBytes: Int = 0
        val unackedSegments = ArrayDeque<UnackedSegment>()
        val pendingIngressFrames = AtomicInteger(0)

        @Volatile var connected: Boolean = false
        @Volatile var clientFinReceived: Boolean = false
        @Volatile var serverFinSent: Boolean = false
        @Volatile var closed: Boolean = false
        @Volatile var lastActiveMs: Long = System.currentTimeMillis()
        @Volatile var selectionKey: SelectionKey? = null
        var dupAckCount: Int = 0
        var lastAckSeen: Long = clientAckedSeq

        fun inFlightBytesLocked(): Int =
            max(0, (serverSeq - clientAckedSeq).toInt())

        fun canReadFromRemoteLocked(): Boolean {
            if (!connected || closed || serverFinSent) return false
            if (pendingIngressFrames.get() >= MAX_PENDING_INGRESS_FRAMES) return false
            val allowedWin = min(clientWindow, 65535)
            return inFlightBytesLocked() + MAX_TCP_SEGMENT <= allowedWin ||
                (inFlightBytesLocked() == 0 && allowedWin > 0)
        }
    }

    private var tunInterface: ParcelFileDescriptor? = null
    private var tunOut: FileOutputStream? = null
    private val tunWriteLock = Any()

    private var ingressShaper: FqCodelShaper? = null
    private var egressShaper: FqCodelShaper? = null
    private var selector: Selector? = null
    private val selectorTasks = ConcurrentLinkedQueue<Runnable>()

    private val udpSessions = ConcurrentHashMap<FlowKey, UdpSession>()
    private val tcpSessions = ConcurrentHashMap<FlowKey, TcpSession>()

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

        // Allow IPv6 natively over underlying Wi-Fi/5G so IPv6-primary networks (e.g., Jio/Airtel 5G) never lose connectivity
        try {
            builder.allowFamily(OsConstants.AF_INET6)
        } catch (_: Throwable) {
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        if (cfg.customDns) {
            builder.addDnsServer("1.1.1.1")
            builder.addDnsServer("8.8.8.8")
        }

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
        selectorTasks.clear()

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

    private fun postToSelector(task: () -> Unit) {
        val sel = selector ?: return
        selectorTasks.add(Runnable { task() })
        try {
            sel.wakeup()
        } catch (_: Throwable) {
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

            if (PacketUtils.getIpVersion(buffer, len) != 4 || len < 20) continue
            val ihl = PacketUtils.getIpv4HeaderLength(buffer)
            if (ihl < 20 || len < ihl) continue

            val proto = PacketUtils.getIpv4Protocol(buffer)
            val srcIp = PacketUtils.getIpv4Src(buffer)
            val dstIp = PacketUtils.getIpv4Dst(buffer)
            if (PacketUtils.isMulticastOrBroadcast(dstIp)) continue

            when (proto) {
                PacketUtils.PROTO_UDP -> handleOutboundUdp(buffer, len, ihl, srcIp, dstIp)
                PacketUtils.PROTO_TCP -> handleOutboundTcp(buffer, len, ihl, srcIp, dstIp)
            }
        }
    }

    // ==================== UDP ENGINE ====================

    private fun handleOutboundUdp(buf: ByteArray, len: Int, ihl: Int, srcIp: Int, dstIp: Int) {
        if (len < ihl + 8) return
        val srcPort = PacketUtils.getUShort(buf, ihl)
        val dstPort = PacketUtils.getUShort(buf, ihl + 2)
        val udpLen = PacketUtils.getUShort(buf, ihl + 4)
        val payloadOffset = ihl + 8
        val payloadLen = (udpLen - 8).coerceIn(0, len - payloadOffset)

        val key = FlowKey(PacketUtils.PROTO_UDP, srcIp, srcPort, dstIp, dstPort)
        val isInteractive = dstPort == 53 || payloadLen <= 220

        val copy = ByteArray(payloadLen)
        if (payloadLen > 0) {
            System.arraycopy(buf, payloadOffset, copy, 0, payloadLen)
        }

        egressShaper?.enqueue(key.flowHash(), payloadLen + 28, isInteractive, allowDrop = !isInteractive) {
            postToSelector {
                sendUdpOnSelector(key, isInteractive, copy)
            }
        }
    }

    private fun sendUdpOnSelector(key: FlowKey, isInteractive: Boolean, payload: ByteArray) {
        val sel = selector ?: return
        var session = udpSessions[key]
        if (session == null || !session.channel.isOpen) {
            session = try {
                val ch = DatagramChannel.open()
                ch.configureBlocking(false)
                if (!protect(ch.socket())) {
                    ch.close()
                    return
                }
                val dstAddr = InetAddress.getByAddress(PacketUtils.ipIntToBytes(key.dstIp))
                ch.connect(InetSocketAddress(dstAddr, key.dstPort))
                val s = UdpSession(key, ch, isInteractive)
                ch.register(sel, SelectionKey.OP_READ, s)
                udpSessions[key] = s
                s
            } catch (_: Throwable) {
                return
            }
        }

        session.lastActiveMs = System.currentTimeMillis()
        try {
            session.channel.write(ByteBuffer.wrap(payload))
        } catch (_: Throwable) {
            udpSessions.remove(key)
            try { session.channel.close() } catch (_: Throwable) {}
        }
    }

    private fun handleInboundUdp(sk: SelectionKey, session: UdpSession, udpRxBuf: ByteBuffer) {
        if (!sk.isReadable) return
        udpRxBuf.clear()
        val n = try {
            session.channel.read(udpRxBuf)
        } catch (_: Throwable) {
            udpSessions.remove(session.key)
            try { session.channel.close() } catch (_: Throwable) {}
            return
        }
        if (n <= 0 || n > TUN_MTU - 28) return

        session.lastActiveMs = System.currentTimeMillis()
        val payload = ByteArray(n)
        udpRxBuf.flip()
        udpRxBuf.get(payload)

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

        ingressShaper?.enqueue(session.key.flowHash(), ipPacket.size, isInteractive, allowDrop = !isInteractive) {
            writeToTun(ipPacket)
        }
    }

    // ==================== RELIABLE FLOW-CONTROLLED TCP ENGINE ====================

    private fun handleOutboundTcp(buf: ByteArray, len: Int, ihl: Int, srcIp: Int, dstIp: Int) {
        if (len < ihl + 20) return
        val srcPort = PacketUtils.getUShort(buf, ihl)
        val dstPort = PacketUtils.getUShort(buf, ihl + 2)
        val seq = PacketUtils.getUInt(buf, ihl + 4)
        val ack = PacketUtils.getUInt(buf, ihl + 8)
        val dataOffset = ((buf[ihl + 12].toInt() ushr 4) and 0x0F) * 4
        val flags = buf[ihl + 13].toInt() and 0xFF
        val win = PacketUtils.getUShort(buf, ihl + 14)
        val payloadOffset = ihl + dataOffset
        val payloadLen = (len - payloadOffset).coerceAtLeast(0)

        val key = FlowKey(PacketUtils.PROTO_TCP, srcIp, srcPort, dstIp, dstPort)

        if ((flags and PacketUtils.TCP_RST) != 0) {
            postToSelector { closeTcpSessionOnSelector(key, sendRst = false) }
            return
        }

        if ((flags and PacketUtils.TCP_SYN) != 0 && (flags and PacketUtils.TCP_ACK) == 0) {
            val existing = tcpSessions[key]
            if (existing != null && !existing.closed) {
                // Retransmitted SYN: do not kill an in-progress handshake
                if (existing.connected) {
                    val synAck = PacketUtils.buildIpv4TcpPacket(
                        srcIp = key.dstIp,
                        srcPort = key.dstPort,
                        dstIp = key.srcIp,
                        dstPort = key.srcPort,
                        seqNum = (existing.serverSeq - 1) and 0xFFFFFFFFL,
                        ackNum = existing.clientNextSeq,
                        flags = PacketUtils.TCP_SYN or PacketUtils.TCP_ACK,
                        windowSize = 65535,
                        mssOption = MAX_TCP_SEGMENT
                    )
                    writeToTun(synAck)
                }
                return
            }

            val isInteractive = dstPort == 9339 || dstPort == 53 || dstPort == 853
            postToSelector { createTcpSessionOnSelector(key, seq, win, isInteractive) }
            return
        }

        val session = tcpSessions[key] ?: run {
            // Unknown connection: reply with RST so app recovers immediately
            if ((flags and PacketUtils.TCP_ACK) != 0) {
                val rst = PacketUtils.buildIpv4TcpPacket(
                    srcIp = dstIp,
                    srcPort = dstPort,
                    dstIp = srcIp,
                    dstPort = srcPort,
                    seqNum = ack,
                    ackNum = (seq + payloadLen) and 0xFFFFFFFFL,
                    flags = PacketUtils.TCP_RST,
                    windowSize = 0
                )
                writeToTun(rst)
            }
            return
        }

        session.lastActiveMs = System.currentTimeMillis()
        var shouldResumeRead = false
        var retransmitPkt: ByteArray? = null

        // Process ACK & Client Window Update
        if ((flags and PacketUtils.TCP_ACK) != 0) {
            synchronized(session.stateLock) {
                session.clientWindow = win
                val ackDelta = (ack - session.clientAckedSeq).toInt()
                if (ackDelta > 0) {
                    session.clientAckedSeq = ack
                    session.dupAckCount = 0
                    session.lastAckSeen = ack
                    while (session.unackedSegments.isNotEmpty()) {
                        val head = session.unackedSegments.peekFirst() ?: break
                        if ((ack - head.endSeq).toInt() >= 0) {
                            session.unackedSegments.removeFirst()
                        } else {
                            break
                        }
                    }
                } else if (ackDelta == 0 && payloadLen == 0 && session.unackedSegments.isNotEmpty()) {
                    if (ack == session.lastAckSeen) {
                        session.dupAckCount++
                        if (session.dupAckCount == 3) {
                            val head = session.unackedSegments.peekFirst()
                            if (head != null) {
                                head.lastSentMs = System.currentTimeMillis()
                                retransmitPkt = head.packet
                            }
                            session.dupAckCount = 0
                        }
                    }
                }
                if (session.canReadFromRemoteLocked()) {
                    shouldResumeRead = true
                }
            }
        }

        retransmitPkt?.let { writeToTun(it) }
        if (shouldResumeRead) {
            postToSelector { updateTcpInterestOps(session) }
        }

        // Process Outbound Payload
        if (payloadLen > 0) {
            var acceptedChunk = false
            var advWindow = 0
            var curServerSeq = 0L
            var curClientNextSeq = 0L

            synchronized(session.stateLock) {
                val seqDiff = (seq - session.clientNextSeq).toInt()
                if (seqDiff == 0 && session.outboundBufferedBytes + payloadLen <= MAX_TCP_OUTBOUND_BUFFER * 2) {
                    val copy = ByteArray(payloadLen)
                    System.arraycopy(buf, payloadOffset, copy, 0, payloadLen)
                    session.outboundQueue.addLast(ByteBuffer.wrap(copy))
                    session.outboundBufferedBytes += payloadLen
                    session.clientNextSeq = (seq + payloadLen) and 0xFFFFFFFFL
                    acceptedChunk = true
                }
                advWindow = (MAX_TCP_OUTBOUND_BUFFER - session.outboundBufferedBytes).coerceIn(0, 65535)
                curServerSeq = session.serverSeq
                curClientNextSeq = session.clientNextSeq
            }

            // Always send ACK with accurate remaining receive window (provides smooth upload backpressure)
            val ackPkt = PacketUtils.buildIpv4TcpPacket(
                srcIp = key.dstIp,
                srcPort = key.dstPort,
                dstIp = key.srcIp,
                dstPort = key.srcPort,
                seqNum = curServerSeq,
                ackNum = curClientNextSeq,
                flags = PacketUtils.TCP_ACK,
                windowSize = advWindow
            )
            writeToTun(ackPkt)

            if (acceptedChunk) {
                val interactiveSeg = session.isInteractive || payloadLen <= 180
                egressShaper?.enqueue(key.flowHash(), payloadLen + 40, interactiveSeg, allowDrop = false) {
                    synchronized(session.stateLock) {
                        session.egressAllowedBytes += payloadLen
                    }
                    postToSelector { flushOutboundTcpOnSelector(session) }
                }
            }
        }

        // Process Client FIN (proper TCP half-close)
        if ((flags and PacketUtils.TCP_FIN) != 0) {
            var curServerSeq = 0L
            var curClientNextSeq = 0L
            var ackNeeded = false

            synchronized(session.stateLock) {
                if (!session.clientFinReceived && ((seq + payloadLen) and 0xFFFFFFFFL) == session.clientNextSeq) {
                    session.clientFinReceived = true
                    session.clientNextSeq = (session.clientNextSeq + 1) and 0xFFFFFFFFL
                    curServerSeq = session.serverSeq
                    curClientNextSeq = session.clientNextSeq
                    ackNeeded = true
                }
            }

            if (ackNeeded) {
                val finAck = PacketUtils.buildIpv4TcpPacket(
                    srcIp = key.dstIp,
                    srcPort = key.dstPort,
                    dstIp = key.srcIp,
                    dstPort = key.srcPort,
                    seqNum = curServerSeq,
                    ackNum = curClientNextSeq,
                    flags = PacketUtils.TCP_ACK,
                    windowSize = 65535
                )
                writeToTun(finAck)
                postToSelector { flushOutboundTcpOnSelector(session) }
            }
        }
    }

    private fun createTcpSessionOnSelector(key: FlowKey, clientIsn: Long, clientWin: Int, isInteractive: Boolean) {
        val sel = selector ?: return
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
                serverSeq = serverIsn,
                clientAckedSeq = (serverIsn + 1) and 0xFFFFFFFFL,
                clientWindow = if (clientWin > 0) clientWin else 65535
            )

            tcpSessions[key] = session
            val immediatelyConnected = ch.connect(InetSocketAddress(dstAddr, key.dstPort))
            if (immediatelyConnected) {
                onTcpConnectedOnSelector(session, sel)
            } else {
                session.selectionKey = ch.register(sel, SelectionKey.OP_CONNECT, session)
            }
        } catch (_: Throwable) {
            tcpSessions.remove(key)
            val rst = PacketUtils.buildIpv4TcpPacket(
                srcIp = key.dstIp,
                srcPort = key.dstPort,
                dstIp = key.srcIp,
                dstPort = key.srcPort,
                seqNum = 0L,
                ackNum = (clientIsn + 1) and 0xFFFFFFFFL,
                flags = PacketUtils.TCP_RST or PacketUtils.TCP_ACK,
                windowSize = 0
            )
            writeToTun(rst)
        }
    }

    private fun onTcpConnectedOnSelector(session: TcpSession, sel: Selector) {
        val synAck: ByteArray
        synchronized(session.stateLock) {
            session.connected = true
            synAck = PacketUtils.buildIpv4TcpPacket(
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
            session.clientAckedSeq = session.serverSeq
        }
        writeToTun(synAck)
        session.selectionKey = session.channel.register(sel, SelectionKey.OP_READ, session)
    }

    private fun flushOutboundTcpOnSelector(session: TcpSession) {
        if (session.closed || !session.connected || !session.channel.isOpen) return

        var sendWindowUpdate = false
        var advWindow = 65535
        var curServerSeq = 0L
        var curClientNextSeq = 0L
        var shouldShutdownOutput = false
        var shouldCloseBothDone = false

        try {
            synchronized(session.stateLock) {
                val prevBuffered = session.outboundBufferedBytes
                while (session.outboundQueue.isNotEmpty() && session.egressAllowedBytes > 0) {
                    val buf = session.outboundQueue.peekFirst() ?: break
                    val origLimit = buf.limit()
                    val canWrite = min(buf.remaining(), session.egressAllowedBytes)
                    buf.limit(buf.position() + canWrite)
                    val written = session.channel.write(buf)
                    buf.limit(origLimit)

                    if (written > 0) {
                        session.outboundBufferedBytes -= written
                        session.egressAllowedBytes -= written
                        if (!buf.hasRemaining()) {
                            session.outboundQueue.removeFirst()
                        }
                    } else {
                        // Kernel socket send buffer is temporarily full; wait for OP_WRITE
                        break
                    }
                }

                // If Android previously saw a small/zero window and space freed up, send a Window Update ACK
                if (prevBuffered > MAX_TCP_OUTBOUND_BUFFER / 2 && session.outboundBufferedBytes <= MAX_TCP_OUTBOUND_BUFFER / 2) {
                    sendWindowUpdate = true
                    advWindow = (MAX_TCP_OUTBOUND_BUFFER - session.outboundBufferedBytes).coerceIn(0, 65535)
                    curServerSeq = session.serverSeq
                    curClientNextSeq = session.clientNextSeq
                }

                if (session.clientFinReceived && session.outboundQueue.isEmpty()) {
                    shouldShutdownOutput = true
                    if (session.serverFinSent) {
                        shouldCloseBothDone = true
                    }
                }
            }

            if (sendWindowUpdate) {
                val winAck = PacketUtils.buildIpv4TcpPacket(
                    srcIp = session.key.dstIp,
                    srcPort = session.key.dstPort,
                    dstIp = session.key.srcIp,
                    dstPort = session.key.srcPort,
                    seqNum = curServerSeq,
                    ackNum = curClientNextSeq,
                    flags = PacketUtils.TCP_ACK,
                    windowSize = advWindow
                )
                writeToTun(winAck)
            }

            if (shouldShutdownOutput) {
                try { session.channel.shutdownOutput() } catch (_: Throwable) {}
            }

            if (shouldCloseBothDone) {
                closeTcpSessionOnSelector(session.key, sendRst = false)
            } else {
                updateTcpInterestOps(session)
            }
        } catch (_: Throwable) {
            closeTcpSessionOnSelector(session.key, sendRst = true)
        }
    }

    private fun updateTcpInterestOps(session: TcpSession) {
        val sk = session.selectionKey ?: return
        if (!sk.isValid || session.closed || !session.connected) return

        var ops = 0
        synchronized(session.stateLock) {
            if (session.canReadFromRemoteLocked()) {
                ops = ops or SelectionKey.OP_READ
            }
            if (session.outboundQueue.isNotEmpty() && session.egressAllowedBytes > 0) {
                ops = ops or SelectionKey.OP_WRITE
            }
        }
        try {
            if (sk.interestOps() != ops) {
                sk.interestOps(ops)
            }
        } catch (_: Throwable) {
        }
    }

    private fun handleInboundTcp(sk: SelectionKey, session: TcpSession, sel: Selector, tcpRxBuf: ByteBuffer) {
        try {
            if (sk.isConnectable) {
                if (session.channel.finishConnect()) {
                    onTcpConnectedOnSelector(session, sel)
                }
                return
            }

            if (sk.isWritable) {
                flushOutboundTcpOnSelector(session)
            }

            if (sk.isValid && sk.isReadable) {
                val maxRead: Int
                synchronized(session.stateLock) {
                    if (!session.canReadFromRemoteLocked()) {
                        updateTcpInterestOps(session)
                        return
                    }
                    val remWin = min(session.clientWindow, 65535) - session.inFlightBytesLocked()
                    maxRead = remWin.coerceIn(1, MAX_TCP_SEGMENT)
                }

                tcpRxBuf.clear()
                tcpRxBuf.limit(maxRead)
                val n = session.channel.read(tcpRxBuf)

                if (n < 0) {
                    val finPkt: ByteArray
                    var shouldCloseNow = false
                    synchronized(session.stateLock) {
                        if (session.serverFinSent) return
                        session.serverFinSent = true
                        val finSeq = session.serverSeq
                        session.serverSeq = (session.serverSeq + 1) and 0xFFFFFFFFL
                        finPkt = PacketUtils.buildIpv4TcpPacket(
                            srcIp = session.key.dstIp,
                            srcPort = session.key.dstPort,
                            dstIp = session.key.srcIp,
                            dstPort = session.key.srcPort,
                            seqNum = finSeq,
                            ackNum = session.clientNextSeq,
                            flags = PacketUtils.TCP_FIN or PacketUtils.TCP_ACK,
                            windowSize = 65535
                        )
                        shouldCloseNow = session.clientFinReceived && session.outboundQueue.isEmpty()
                    }
                    session.pendingIngressFrames.incrementAndGet()
                    ingressShaper?.enqueue(session.key.flowHash(), finPkt.size, isInteractive = true, allowDrop = false) {
                        writeToTun(finPkt)
                        session.pendingIngressFrames.decrementAndGet()
                        if (shouldCloseNow) {
                            postToSelector { closeTcpSessionOnSelector(session.key, sendRst = false) }
                        }
                    }
                    updateTcpInterestOps(session)
                    return
                }

                if (n == 0) return

                session.lastActiveMs = System.currentTimeMillis()
                val chunk = ByteArray(n)
                tcpRxBuf.flip()
                tcpRxBuf.get(chunk)

                val ipPacket: ByteArray
                synchronized(session.stateLock) {
                    val seqForSegment = session.serverSeq
                    val endSeq = (seqForSegment + n) and 0xFFFFFFFFL
                    session.serverSeq = endSeq

                    val advWin = (MAX_TCP_OUTBOUND_BUFFER - session.outboundBufferedBytes).coerceIn(0, 65535)
                    ipPacket = PacketUtils.buildIpv4TcpPacket(
                        srcIp = session.key.dstIp,
                        srcPort = session.key.dstPort,
                        dstIp = session.key.srcIp,
                        dstPort = session.key.srcPort,
                        seqNum = seqForSegment,
                        ackNum = session.clientNextSeq,
                        flags = PacketUtils.TCP_PSH or PacketUtils.TCP_ACK,
                        windowSize = advWin,
                        payload = chunk,
                        payloadOffset = 0,
                        payloadLen = n
                    )
                    session.unackedSegments.addLast(UnackedSegment(endSeq, ipPacket, System.currentTimeMillis()))
                }

                session.pendingIngressFrames.incrementAndGet()
                val isInteractive = session.isInteractive || n <= 180
                ingressShaper?.enqueue(session.key.flowHash(), ipPacket.size, isInteractive, allowDrop = false) {
                    if (!session.closed) {
                        writeToTun(ipPacket)
                    }
                    session.pendingIngressFrames.decrementAndGet()
                    postToSelector { updateTcpInterestOps(session) }
                }

                updateTcpInterestOps(session)
            }
        } catch (_: Throwable) {
            closeTcpSessionOnSelector(session.key, sendRst = true)
        }
    }

    private fun closeTcpSessionOnSelector(key: FlowKey, sendRst: Boolean) {
        val session = tcpSessions.remove(key) ?: return
        if (session.closed) return
        session.closed = true
        try { session.selectionKey?.cancel() } catch (_: Throwable) {}
        try { session.channel.close() } catch (_: Throwable) {}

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

    // ==================== SELECTOR LOOP ====================

    private fun runSelectorLoop() {
        val sel = selector ?: return
        val tcpRxBuf = ByteBuffer.allocate(MAX_TCP_SEGMENT)
        val udpRxBuf = ByteBuffer.allocate(65535)
        var lastRetransmitMs = System.currentTimeMillis()
        var lastCleanupMs = System.currentTimeMillis()

        while (isRunning) {
            try {
                // Drain all pending cross-thread tasks safely on the selector thread
                while (true) {
                    val task = selectorTasks.poll() ?: break
                    try { task.run() } catch (_: Throwable) {}
                }

                val ready = sel.select(20L)
                if (ready > 0) {
                    val iter = sel.selectedKeys().iterator()
                    while (iter.hasNext()) {
                        val sk = iter.next()
                        iter.remove()
                        if (!sk.isValid) continue

                        when (val att = sk.attachment()) {
                            is UdpSession -> handleInboundUdp(sk, att, udpRxBuf)
                            is TcpSession -> handleInboundTcp(sk, att, sel, tcpRxBuf)
                        }
                    }
                }

                val now = System.currentTimeMillis()
                if (now - lastRetransmitMs > 200L) {
                    lastRetransmitMs = now
                    retransmitStaleTcpSegments(now)
                }

                if (now - lastCleanupMs > 10_000L) {
                    lastCleanupMs = now
                    cleanupStaleSessions(now)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun retransmitStaleTcpSegments(nowMs: Long) {
        for (session in tcpSessions.values) {
            if (session.closed || !session.connected) continue
            var pktToResend: ByteArray? = null
            synchronized(session.stateLock) {
                val head = session.unackedSegments.peekFirst()
                if (head != null && nowMs - head.lastSentMs >= 350L) {
                    head.lastSentMs = nowMs
                    pktToResend = head.packet
                }
            }
            pktToResend?.let { writeToTun(it) }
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
            if (nowMs - e.value.lastActiveMs > 90_000L) {
                closeTcpSessionOnSelector(e.key, sendRst = false)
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

        tcpSessions.values.forEach {
            it.closed = true
            try { it.channel.close() } catch (_: Throwable) {}
        }
        tcpSessions.clear()
        selectorTasks.clear()

        try { selector?.wakeup() } catch (_: Throwable) {}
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
