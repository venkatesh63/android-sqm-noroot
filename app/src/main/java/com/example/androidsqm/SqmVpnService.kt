package com.example.androidsqm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

data class VpnDashboardState(
    val isRunning: Boolean = false,
    val statusMessage: String = "Stopped",
    val downloadStats: ShaperStats = ShaperStats(),
    val uploadStats: ShaperStats = ShaperStats()
)

class SqmVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.example.androidsqm.START"
        const val ACTION_STOP = "com.example.androidsqm.STOP"

        const val EXTRA_DOWN_KBPS = "down_kbps"
        const val EXTRA_UP_KBPS = "up_kbps"
        const val EXTRA_OVERHEAD = "overhead"
        const val EXTRA_TARGET_MS = "target_ms"
        const val EXTRA_INTERVAL_MS = "interval_ms"
        const val EXTRA_MODE = "mode"

        private const val CHANNEL_ID = "sqm_vpn_channel"
        private const val NOTIF_ID = 1001
        private const val MAX_TCP_FLOW_QUEUE = 64
        private const val TCP_MSS = 1440

        private val _dashboard = MutableStateFlow(VpnDashboardState())
        val dashboard: StateFlow<VpnDashboardState> = _dashboard
    }

    private data class FlowKey(
        val srcIp: Int,
        val srcPort: Int,
        val dstIp: Int,
        val dstPort: Int,
        val protocol: Int
    )

    private class UdpSession(
        val key: FlowKey,
        val channel: DatagramChannel,
        @Volatile var lastActiveMs: Long = System.currentTimeMillis()
    )

    private class TcpSession(
        val key: FlowKey,
        val channel: SocketChannel,
        @Volatile var mySeq: Long,
        @Volatile var clientNextSeq: Long,
        @Volatile var connected: Boolean = false,
        @Volatile var lastActiveMs: Long = System.currentTimeMillis()
    )

    private sealed class UploadAction {
        data class SendUdp(val session: UdpSession, val payload: ByteArray) : UploadAction()
        data class SendTcp(val session: TcpSession, val payload: ByteArray) : UploadAction()
    }

    private var vpnInterface: ParcelFileDescriptor? = null
    private val running = AtomicBoolean(false)
    private var selector: Selector? = null
    private val pendingSelectorTasks = ConcurrentLinkedQueue<Runnable>()

    private val udpSessions = ConcurrentHashMap<FlowKey, UdpSession>()
    private val tcpSessions = ConcurrentHashMap<FlowKey, TcpSession>()

    private lateinit var uploadShaper: FqCodelShaper<UploadAction>
    private lateinit var downloadShaper: FqCodelShaper<ByteArray>

    private var tunOutStream: FileOutputStream? = null
    private val tunWriteLock = Any()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpn()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val cfg = SqmNoRootConfig(
                    downloadKbps = intent.getIntExtra(EXTRA_DOWN_KBPS, 185000),
                    uploadKbps = intent.getIntExtra(EXTRA_UP_KBPS, 185000),
                    overheadBytes = intent.getIntExtra(EXTRA_OVERHEAD, 0),
                    targetMs = intent.getIntExtra(EXTRA_TARGET_MS, 5),
                    intervalMs = intent.getIntExtra(EXTRA_INTERVAL_MS, 100),
                    mode = runCatching {
                        ShaperMode.valueOf(intent.getStringExtra(EXTRA_MODE) ?: ShaperMode.FQ_CODEL.name)
                    }.getOrDefault(ShaperMode.FQ_CODEL)
                )
                startVpn(cfg)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopVpn()
        super.onDestroy()
    }

    override fun onRevoke() {
        stopVpn()
        super.onRevoke()
    }

    private fun postToSelector(task: Runnable) {
        pendingSelectorTasks.add(task)
        selector?.wakeup()
    }

    private fun startVpn(cfg: SqmNoRootConfig) {
        stopVpn()
        startForegroundCompat(cfg)

        try {
            val builder = Builder()
                .setSession("Android SQM (No-Root v1.3)")
                .setMtu(1500)
                .addAddress("10.10.0.2", 32)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")

            runCatching { builder.addDisallowedApplication(packageName) }

            val pfd = builder.establish() ?: run {
                _dashboard.value = VpnDashboardState(false, "Failed to establish VPN interface")
                stopSelf()
                return
            }

            vpnInterface = pfd
            tunOutStream = FileOutputStream(pfd.fileDescriptor)
            selector = Selector.open()

            uploadShaper = FqCodelShaper(
                bandwidthKbps = cfg.uploadKbps,
                overheadBytes = cfg.overheadBytes,
                targetMs = cfg.targetMs,
                intervalMs = cfg.intervalMs
            )
            downloadShaper = FqCodelShaper(
                bandwidthKbps = cfg.downloadKbps,
                overheadBytes = cfg.overheadBytes,
                targetMs = cfg.targetMs,
                intervalMs = cfg.intervalMs
            )

            running.set(true)
            _dashboard.value = VpnDashboardState(
                isRunning = true,
                statusMessage = "Active: ${cfg.mode.label} (${cfg.downloadKbps}k down / ${cfg.uploadKbps}k up)"
            )

            Thread({ tunReaderLoop(pfd) }, "SQM-TunReader").start()
            Thread({ networkSelectorLoop() }, "SQM-NetSelector").start()
            Thread({ uploadPacerLoop() }, "SQM-UploadPacer").start()
            Thread({ downloadPacerLoop() }, "SQM-DownloadPacer").start()
            Thread({ statsReporterLoop(cfg) }, "SQM-Stats").start()
        } catch (e: Exception) {
            _dashboard.value = VpnDashboardState(false, "Error: ${e.message}")
            stopVpn()
        }
    }

    private fun stopVpn() {
        running.set(false)
        pendingSelectorTasks.clear()
        runCatching { selector?.wakeup() }
        runCatching { selector?.close() }
        selector = null

        udpSessions.values.forEach { runCatching { it.channel.close() } }
        udpSessions.clear()

        tcpSessions.values.forEach { runCatching { it.channel.close() } }
        tcpSessions.clear()

        runCatching { vpnInterface?.close() }
        vpnInterface = null
        tunOutStream = null

        _dashboard.value = VpnDashboardState(isRunning = false, statusMessage = "Stopped")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun tunReaderLoop(pfd: ParcelFileDescriptor) {
        val input = FileInputStream(pfd.fileDescriptor)
        val packet = ByteArray(32767)
        while (running.get()) {
            val length = try {
                input.read(packet)
            } catch (_: Exception) {
                break
            }
            if (length <= 0) continue

            val ip = PacketUtils.parseIp4Header(packet, length) ?: continue
            when (ip.protocol) {
                PacketUtils.PROTO_UDP -> handleOutgoingUdp(ip, packet)
                PacketUtils.PROTO_TCP -> handleOutgoingTcp(ip, packet)
            }
        }
    }

    private fun handleOutgoingUdp(ip: PacketUtils.Ip4Header, pkt: ByteArray) {
        val offset = ip.ihlBytes
        if (ip.totalLength < offset + 8) return

        val srcPort = PacketUtils.readU16(pkt, offset)
        val dstPort = PacketUtils.readU16(pkt, offset + 2)
        val payloadOffset = offset + 8
        val payloadLen = (ip.totalLength - payloadOffset).coerceAtLeast(0)
        val payload = pkt.copyOfRange(payloadOffset, payloadOffset + payloadLen)

        val key = FlowKey(ip.srcIp, srcPort, ip.dstIp, dstPort, PacketUtils.PROTO_UDP)
        val session = udpSessions.getOrPut(key) {
            val ch = DatagramChannel.open()
            protect(ch.socket())
            ch.configureBlocking(false)
            ch.connect(InetSocketAddress(ip.dstInetAddress(), dstPort))
            val s = UdpSession(key, ch)
            postToSelector {
                selector?.let { sel ->
                    runCatching { ch.register(sel, SelectionKey.OP_READ, s) }
                }
            }
            s
        }
        session.lastActiveMs = System.currentTimeMillis()
        uploadShaper.enqueue(key.hashCode(), UploadAction.SendUdp(session, payload), ip.totalLength, droppable = true)
    }

    private fun handleOutgoingTcp(ip: PacketUtils.Ip4Header, pkt: ByteArray) {
        val offset = ip.ihlBytes
        if (ip.totalLength < offset + 20) return

        val srcPort = PacketUtils.readU16(pkt, offset)
        val dstPort = PacketUtils.readU16(pkt, offset + 2)
        val seqNum = PacketUtils.readU32(pkt, offset + 4)
        val dataOffset = ((pkt[offset + 12].toInt() ushr 4) and 0x0F) * 4
        val flags = pkt[offset + 13].toInt() and 0xFF
        val payloadOffset = offset + dataOffset
        val payloadLen = (ip.totalLength - payloadOffset).coerceAtLeast(0)

        val key = FlowKey(ip.srcIp, srcPort, ip.dstIp, dstPort, PacketUtils.PROTO_TCP)

        if ((flags and PacketUtils.TCP_RST) != 0) {
            closeTcpSession(key)
            return
        }

        if ((flags and PacketUtils.TCP_SYN) != 0 && (flags and PacketUtils.TCP_ACK) == 0) {
            closeTcpSession(key)
            try {
                val ch = SocketChannel.open()
                protect(ch.socket())
                ch.configureBlocking(false)
                ch.socket().tcpNoDelay = true
                runCatching {
                    ch.socket().receiveBufferSize = 262144
                    ch.socket().sendBufferSize = 262144
                }
                val initialSeq = (System.nanoTime() and 0x7FFFFFFFL)
                val session = TcpSession(
                    key = key,
                    channel = ch,
                    mySeq = initialSeq,
                    clientNextSeq = (seqNum + 1L) and 0xFFFFFFFFL
                )
                tcpSessions[key] = session
                val connectedNow = ch.connect(InetSocketAddress(ip.dstInetAddress(), dstPort))
                postToSelector {
                    selector?.let { sel ->
                        val ops = if (connectedNow) SelectionKey.OP_READ else SelectionKey.OP_CONNECT
                        runCatching { ch.register(sel, ops, session) }
                    }
                }
                if (connectedNow) {
                    onTcpConnected(session)
                }
            } catch (_: Exception) {
                val rst = PacketUtils.buildTcpPacket(
                    ip.dstIp, dstPort, ip.srcIp, srcPort,
                    0L, (seqNum + 1L) and 0xFFFFFFFFL,
                    PacketUtils.TCP_RST or PacketUtils.TCP_ACK
                )
                writeToTun(rst)
            }
            return
        }

        val session = tcpSessions[key] ?: return
        session.lastActiveMs = System.currentTimeMillis()

        if ((flags and PacketUtils.TCP_FIN) != 0) {
            session.clientNextSeq = (seqNum + payloadLen + 1L) and 0xFFFFFFFFL
            val finAck = PacketUtils.buildTcpPacket(
                key.dstIp, key.dstPort, key.srcIp, key.srcPort,
                session.mySeq, session.clientNextSeq,
                PacketUtils.TCP_FIN or PacketUtils.TCP_ACK
            )
            writeToTun(finAck)
            closeTcpSession(key)
            return
        }

        if (payloadLen > 0 && session.connected) {
            val diff = ((seqNum - session.clientNextSeq) and 0xFFFFFFFFL)
            if (diff == 0L) {
                val payload = pkt.copyOfRange(payloadOffset, payloadOffset + payloadLen)
                session.clientNextSeq = (seqNum + payloadLen) and 0xFFFFFFFFL
                uploadShaper.enqueue(key.hashCode(), UploadAction.SendTcp(session, payload), ip.totalLength, droppable = false)
            }

            val queued = uploadShaper.flowQueueSize(key.hashCode())
            val advWindow = if (queued >= MAX_TCP_FLOW_QUEUE) 32768 else 65535

            val ackPkt = PacketUtils.buildTcpPacket(
                key.dstIp, key.dstPort, key.srcIp, key.srcPort,
                session.mySeq, session.clientNextSeq,
                PacketUtils.TCP_ACK,
                windowSize = advWindow
            )
            writeToTun(ackPkt)
        }
    }

    private fun onTcpConnected(session: TcpSession) {
        if (session.connected) return
        session.connected = true
        val synAck = PacketUtils.buildTcpPacket(
            session.key.dstIp, session.key.dstPort,
            session.key.srcIp, session.key.srcPort,
            session.mySeq, session.clientNextSeq,
            PacketUtils.TCP_SYN or PacketUtils.TCP_ACK,
            mssOption = TCP_MSS
        )
        session.mySeq = (session.mySeq + 1L) and 0xFFFFFFFFL
        writeToTun(synAck)
    }

    private fun closeTcpSession(key: FlowKey) {
        tcpSessions.remove(key)?.let { runCatching { it.channel.close() } }
    }

    private fun networkSelectorLoop() {
        val readBuf = ByteBuffer.allocate(TCP_MSS)
        var lastCleanup = System.currentTimeMillis()

        while (running.get()) {
            val sel = selector ?: break
            try {
                while (true) {
                    val task = pendingSelectorTasks.poll() ?: break
                    runCatching { task.run() }
                }

                sel.select(2)
                val iter = sel.selectedKeys().iterator()
                while (iter.hasNext()) {
                    val selKey = iter.next()
                    iter.remove()
                    if (!selKey.isValid) continue

                    val attachment = selKey.attachment()
                    when (attachment) {
                        is UdpSession -> if (selKey.isReadable) {
                            readBuf.clear()
                            val n = runCatching { attachment.channel.read(readBuf) }.getOrDefault(-1)
                            if (n > 0) {
                                attachment.lastActiveMs = System.currentTimeMillis()
                                val data = ByteArray(n)
                                readBuf.flip()
                                readBuf.get(data)
                                val resp = PacketUtils.buildUdpPacket(
                                    attachment.key.dstIp, attachment.key.dstPort,
                                    attachment.key.srcIp, attachment.key.srcPort,
                                    data, n
                                )
                                downloadShaper.enqueue(attachment.key.hashCode(), resp, resp.size, droppable = true)
                            }
                        }
                        is TcpSession -> {
                            if (selKey.isConnectable) {
                                val ok = runCatching { attachment.channel.finishConnect() }.getOrDefault(false)
                                if (ok) {
                                    selKey.interestOps(SelectionKey.OP_READ)
                                    onTcpConnected(attachment)
                                } else {
                                    val rst = PacketUtils.buildTcpPacket(
                                        attachment.key.dstIp, attachment.key.dstPort,
                                        attachment.key.srcIp, attachment.key.srcPort,
                                        0L, attachment.clientNextSeq,
                                        PacketUtils.TCP_RST or PacketUtils.TCP_ACK
                                    )
                                    writeToTun(rst)
                                    closeTcpSession(attachment.key)
                                }
                            } else if (selKey.isReadable) {
                                val flowHash = attachment.key.hashCode()
                                for (i in 0 until 8) {
                                    if (downloadShaper.flowQueueSize(flowHash) >= MAX_TCP_FLOW_QUEUE) {
                                        break
                                    }
                                    readBuf.clear()
                                    val n = runCatching { attachment.channel.read(readBuf) }.getOrDefault(-1)
                                    if (n > 0) {
                                        attachment.lastActiveMs = System.currentTimeMillis()
                                        val data = ByteArray(n)
                                        readBuf.flip()
                                        readBuf.get(data)
                                        val resp = PacketUtils.buildTcpPacket(
                                            attachment.key.dstIp, attachment.key.dstPort,
                                            attachment.key.srcIp, attachment.key.srcPort,
                                            attachment.mySeq, attachment.clientNextSeq,
                                            PacketUtils.TCP_PSH or PacketUtils.TCP_ACK,
                                            payload = data,
                                            payloadLen = n
                                        )
                                        attachment.mySeq = (attachment.mySeq + n) and 0xFFFFFFFFL
                                        downloadShaper.enqueue(flowHash, resp, resp.size, droppable = false)
                                    } else {
                                        if (n < 0) {
                                            val fin = PacketUtils.buildTcpPacket(
                                                attachment.key.dstIp, attachment.key.dstPort,
                                                attachment.key.srcIp, attachment.key.srcPort,
                                                attachment.mySeq, attachment.clientNextSeq,
                                                PacketUtils.TCP_FIN or PacketUtils.TCP_ACK
                                            )
                                            writeToTun(fin)
                                            closeTcpSession(attachment.key)
                                        }
                                        break
                                    }
                                }
                            }
                        }
                    }
                }

                val now = System.currentTimeMillis()
                if (now - lastCleanup > 15_000L) {
                    lastCleanup = now
                    udpSessions.entries.removeIf { (_, s) ->
                        if (now - s.lastActiveMs > 45_000L) {
                            runCatching { s.channel.close() }
                            true
                        } else false
                    }
                    tcpSessions.entries.removeIf { (_, s) ->
                        if (now - s.lastActiveMs > 120_000L) {
                            runCatching { s.channel.close() }
                            true
                        } else false
                    }
                }
            } catch (_: Exception) {
                // Keep loop resilient
            }
        }
    }

    private fun uploadPacerLoop() {
        while (running.get()) {
            var sent = 0
            while (sent < 16 && running.get()) {
                val action = uploadShaper.dequeueIfReady() ?: break
                sent++
                when (action) {
                    is UploadAction.SendUdp -> runCatching {
                        action.session.channel.write(ByteBuffer.wrap(action.payload))
                    }
                    is UploadAction.SendTcp -> runCatching {
                        val buf = ByteBuffer.wrap(action.payload)
                        var retries = 0
                        while (buf.hasRemaining() && running.get() && retries < 200) {
                            val written = action.session.channel.write(buf)
                            if (written == 0) {
                                retries++
                                LockSupport.parkNanos(200_000L)
                            }
                        }
                    }
                }
            }
            if (sent == 0) {
                val waitNs = uploadShaper.nextWaitNs()
                if (waitNs > 0L) LockSupport.parkNanos(waitNs)
            }
        }
    }

    private fun downloadPacerLoop() {
        while (running.get()) {
            var sent = 0
            while (sent < 16 && running.get()) {
                val pkt = downloadShaper.dequeueIfReady() ?: break
                sent++
                writeToTun(pkt)
            }
            if (sent == 0) {
                val waitNs = downloadShaper.nextWaitNs()
                if (waitNs > 0L) LockSupport.parkNanos(waitNs)
            }
        }
    }

    private fun statsReporterLoop(cfg: SqmNoRootConfig) {
        while (running.get()) {
            _dashboard.value = VpnDashboardState(
                isRunning = true,
                statusMessage = "Active: ${cfg.mode.label} (${cfg.downloadKbps}k / ${cfg.uploadKbps}k)",
                downloadStats = downloadShaper.snapshotStats(),
                uploadStats = uploadShaper.snapshotStats()
            )
            runCatching { Thread.sleep(1000) }
        }
    }

    private fun writeToTun(packet: ByteArray) {
        synchronized(tunWriteLock) {
            runCatching { tunOutStream?.write(packet) }
        }
    }

    private fun startForegroundCompat(cfg: SqmNoRootConfig) {
        val mgr = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Android SQM VPN",
                NotificationManager.IMPORTANCE_LOW
            )
            mgr.createNotificationChannel(channel)
        }
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Android SQM Active (No Root v1.3)")
            .setContentText("Shaping ${cfg.downloadKbps} kbps down / ${cfg.uploadKbps} kbps up")
            .setSmallIcon(R.drawable.ic_launcher)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }
}
