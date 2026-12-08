package com.example.androidsqm

import java.util.ArrayDeque
import kotlin.math.sqrt

enum class ShaperMode(val label: String) {
    FQ_CODEL("FQ-CoDel (DRR + CoDel AQM)"),
    CAKE_STYLE("CAKE-style (Flow Isolate + Overhead)")
}

data class SqmNoRootConfig(
    val downloadKbps: Int = 150000,
    val uploadKbps: Int = 150000,
    val overheadBytes: Int = 0,
    val targetMs: Int = 3,
    val intervalMs: Int = 50,
    val mode: ShaperMode = ShaperMode.FQ_CODEL
)

data class ShaperStats(
    val activeFlows: Int = 0,
    val packetsForwarded: Long = 0,
    val codelDrops: Long = 0,
    val tailDrops: Long = 0,
    val avgSojournMs: Double = 0.0,
    val currentKbps: Long = 0
)

/**
 * Low-latency userspace FQ-CoDel / CAKE-style scheduler (v1.2):
 * - 5-tuple flow isolation with Deficit Round Robin (DRR) & sparse-flow priority
 * - Tight 2-packet (~3 KB) token-bucket burst to eliminate micro-burst ping spikes
 * - Nanosecond wait calculation for LockSupport.parkNanos() pacing
 * - CoDel AQM drops on droppable (UDP) packets; lossless backpressure pacing for TCP
 */
class FqCodelShaper<T>(
    private val bandwidthKbps: Int,
    private val overheadBytes: Int,
    targetMs: Int = 3,
    intervalMs: Int = 50,
    private val maxTotalPackets: Int = 1024
) {
    private val targetNs: Long = targetMs * 1_000_000L
    private val intervalNs: Long = intervalMs * 1_000_000L
    private val quantum: Int = 1514

    private data class QueuedItem<T>(
        val payload: T,
        val sizeBytes: Int,
        val droppable: Boolean,
        val enqueueTimeNs: Long
    )

    private class FlowQueue<T>(val flowHash: Int) {
        val packets = ArrayDeque<QueuedItem<T>>()
        var deficit: Int = 0
        var isNew: Boolean = true
        var active: Boolean = false

        var firstAboveTimeNs: Long = 0L
        var dropNextNs: Long = 0L
        var count: Int = 0
        var dropping: Boolean = false
    }

    private val flows = HashMap<Int, FlowQueue<T>>()
    private val newFlows = ArrayDeque<FlowQueue<T>>()
    private val oldFlows = ArrayDeque<FlowQueue<T>>()

    private var totalQueuedPackets = 0

    // Tight 2-packet burst (~3 KB) for A+ bufferbloat control
    private val bytesPerNs: Double = (bandwidthKbps.coerceAtLeast(64) * 1000.0 / 8.0) / 1_000_000_000.0
    private val maxBurstBytes: Double = (quantum * 2).toDouble()
    private var tokensBytes: Double = maxBurstBytes
    private var lastRefillNs: Long = System.nanoTime()

    // Metrics
    @Volatile var packetsForwarded: Long = 0L; private set
    @Volatile var codelDrops: Long = 0L; private set
    @Volatile var tailDrops: Long = 0L; private set
    private var sojournSumNs: Long = 0L
    private var sojournSamples: Long = 0L
    private var bytesWindow: Long = 0L
    private var windowStartNs: Long = System.nanoTime()
    @Volatile private var lastMeasuredKbps: Long = 0L

    @Synchronized
    fun flowQueueSize(flowHash: Int): Int = flows[flowHash]?.packets?.size ?: 0

    @Synchronized
    fun enqueue(flowHash: Int, item: T, sizeBytes: Int, droppable: Boolean): Boolean {
        if (droppable && totalQueuedPackets >= maxTotalPackets) {
            val fattest = flows.values
                .filter { it.packets.isNotEmpty() && it.packets.peekFirst()?.droppable == true }
                .maxByOrNull { it.packets.size }
            if (fattest != null) {
                fattest.packets.pollFirst()
                totalQueuedPackets--
                tailDrops++
            } else {
                tailDrops++
                return false
            }
        }

        val fq = flows.getOrPut(flowHash) { FlowQueue(flowHash) }
        fq.packets.addLast(QueuedItem(item, sizeBytes, droppable, System.nanoTime()))
        totalQueuedPackets++

        if (!fq.active) {
            fq.active = true
            fq.isNew = true
            fq.deficit = quantum
            newFlows.addLast(fq)
        }
        return true
    }

    @Synchronized
    fun dequeueIfReady(): T? {
        if (totalQueuedPackets == 0) return null

        val now = System.nanoTime()
        refillTokens(now)
        if (tokensBytes < 0.0) return null

        val fq = pickNextFlow() ?: return null
        val pkt = codelDequeue(fq, now)

        if (fq.packets.isEmpty()) {
            if (fq.isNew) {
                fq.isNew = false
                fq.deficit = quantum
                oldFlows.addLast(fq)
            } else {
                fq.active = false
                flows.remove(fq.flowHash)
            }
        } else {
            val wireSize = (pkt?.sizeBytes ?: 0) + overheadBytes
            fq.deficit -= wireSize
            if (fq.deficit <= 0) {
                fq.deficit += quantum
                fq.isNew = false
                oldFlows.addLast(fq)
            } else {
                if (fq.isNew) newFlows.addFirst(fq) else oldFlows.addFirst(fq)
            }
        }

        if (pkt != null) {
            val wireBytes = pkt.sizeBytes + overheadBytes
            tokensBytes -= wireBytes
            packetsForwarded++
            bytesWindow += wireBytes
            sojournSumNs += (now - pkt.enqueueTimeNs).coerceAtLeast(0L)
            sojournSamples++
            updateThroughput(now)
            return pkt.payload
        }
        return null
    }

    @Synchronized
    fun nextWaitNs(): Long {
        if (totalQueuedPackets == 0) return 500_000L // 0.5 ms idle park
        val now = System.nanoTime()
        refillTokens(now)
        if (tokensBytes >= 0.0) return 0L
        val neededBytes = -tokensBytes
        val waitNs = (neededBytes / bytesPerNs).toLong()
        return waitNs.coerceIn(50_000L, 5_000_000L) // 0.05 ms - 5 ms
    }

    private fun refillTokens(now: Long) {
        val elapsed = (now - lastRefillNs).coerceAtLeast(0L)
        tokensBytes = (tokensBytes + elapsed * bytesPerNs).coerceAtMost(maxBurstBytes)
        lastRefillNs = now
    }

    private fun pickNextFlow(): FlowQueue<T>? {
        while (newFlows.isNotEmpty()) {
            val f = newFlows.pollFirst()
            if (f.packets.isNotEmpty()) return f
            f.isNew = false
            oldFlows.addLast(f)
        }
        while (oldFlows.isNotEmpty()) {
            val f = oldFlows.pollFirst()
            if (f.packets.isNotEmpty()) return f
            f.active = false
            flows.remove(f.flowHash)
        }
        return null
    }

    private fun codelDequeue(fq: FlowQueue<T>, now: Long): QueuedItem<T>? {
        var pkt = fq.packets.pollFirst() ?: return null
        totalQueuedPackets--

        if (!pkt.droppable) {
            return pkt
        }

        var okToDrop = checkSojourn(fq, pkt, now)
        if (fq.dropping) {
            if (!okToDrop) {
                fq.dropping = false
            } else {
                while (now >= fq.dropNextNs && fq.dropping) {
                    codelDrops++
                    pkt = fq.packets.pollFirst() ?: run {
                        fq.dropping = false
                        return null
                    }
                    totalQueuedPackets--
                    if (!pkt.droppable) return pkt
                    okToDrop = checkSojourn(fq, pkt, now)
                    if (!okToDrop) {
                        fq.dropping = false
                    } else {
                        fq.count++
                        fq.dropNextNs = controlLaw(fq.dropNextNs, fq.count)
                    }
                }
            }
        } else if (okToDrop) {
            codelDrops++
            pkt = fq.packets.pollFirst() ?: return null
            totalQueuedPackets--
            fq.dropping = true
            fq.count = if (fq.count > 2 && now - fq.dropNextNs < 16 * intervalNs) fq.count - 2 else 1
            fq.dropNextNs = controlLaw(now, fq.count)
        }
        return pkt
    }

    private fun checkSojourn(fq: FlowQueue<T>, pkt: QueuedItem<T>, now: Long): Boolean {
        val sojourn = now - pkt.enqueueTimeNs
        if (sojourn < targetNs || fq.packets.isEmpty()) {
            fq.firstAboveTimeNs = 0L
            return false
        }
        if (fq.firstAboveTimeNs == 0L) {
            fq.firstAboveTimeNs = now + intervalNs
            return false
        }
        return now >= fq.firstAboveTimeNs
    }

    private fun controlLaw(t: Long, count: Int): Long {
        return t + (intervalNs / sqrt(count.coerceAtLeast(1).toDouble())).toLong()
    }

    private fun updateThroughput(now: Long) {
        val elapsed = now - windowStartNs
        if (elapsed >= 1_000_000_000L) {
            lastMeasuredKbps = ((bytesWindow * 8L) * 1_000_000_000L / elapsed) / 1000L
            bytesWindow = 0L
            windowStartNs = now
        }
    }

    @Synchronized
    fun snapshotStats(): ShaperStats {
        val now = System.nanoTime()
        if (now - windowStartNs >= 1_500_000_000L) {
            lastMeasuredKbps = 0L
            bytesWindow = 0L
            windowStartNs = now
        }
        val avgMs = if (sojournSamples > 0) (sojournSumNs.toDouble() / sojournSamples) / 1_000_000.0 else 0.0
        return ShaperStats(
            activeFlows = flows.size,
            packetsForwarded = packetsForwarded,
            codelDrops = codelDrops,
            tailDrops = tailDrops,
            avgSojournMs = avgMs,
            currentKbps = lastMeasuredKbps
        )
    }
}
