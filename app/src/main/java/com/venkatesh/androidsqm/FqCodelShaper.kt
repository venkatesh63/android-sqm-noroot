package com.venkatesh.androidsqm

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

class ScheduledFrame(
    val flowHash: Int,
    val byteLength: Int,
    val isPriority: Boolean,
    val allowDrop: Boolean,
    val enqueueNs: Long,
    val action: () -> Unit
)

private class FlowBucket {
    val queue = ArrayDeque<ScheduledFrame>()
    var byteCount: Int = 0
    var deficit: Int = 0
    var state: Int = 0

    var dropping: Boolean = false
    var dropCount: Int = 0
    var firstAboveTimeNs: Long = 0L
    var dropNextNs: Long = 0L
}

/**
 * RFC 8290 FQ-CoDel + Interactive/Game Priority + Token Bucket Shaper.
 * Reliable TCP stream frames set allowDrop = false so pacing & TCP backpressure throttle smoothly
 * without corrupting proxy streams; UDP/QUIC datagrams set allowDrop = true for active CoDel drops.
 */
class FqCodelShaper(
    private val isIngress: Boolean,
    initialMbps: Double,
    initialTargetMs: Double,
    initialIntervalMs: Double,
    initialGamePriority: Boolean
) {
    companion object {
        private const val BUCKET_COUNT = 1024
        private const val BUCKET_MASK = BUCKET_COUNT - 1
        private const val QUANTUM_BYTES = 1500
        private const val MTU_BYTES = 1500
        private const val MAX_GLOBAL_PACKETS = 2048
        private const val MAX_GLOBAL_BYTES = 3 * 1024 * 1024
        private const val MAX_PRIORITY_QUEUE = 512
    }

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val buckets = Array(BUCKET_COUNT) { FlowBucket() }
    private val newFlows = ArrayDeque<Int>()
    private val oldFlows = ArrayDeque<Int>()
    private val priorityQueue = ArrayDeque<ScheduledFrame>()
    private val hashSeed = Random.nextInt()

    @Volatile private var rateBytesPerSec: Double = 10_000_000.0
    @Volatile private var targetNs: Long = 3_000_000L
    @Volatile private var intervalNs: Long = 100_000_000L
    @Volatile private var gamePriorityEnabled: Boolean = true

    private var tokens: Double = 0.0
    private var lastTokenNs: Long = System.nanoTime()

    private val totalPackets = AtomicInteger(0)
    private val totalBytes = AtomicInteger(0)
    private val activeFlows = AtomicInteger(0)
    private val bytesSent = AtomicLong(0L)
    private val packetsDropped = AtomicLong(0L)
    private val priorityPackets = AtomicLong(0L)
    private val lastSojournNs = AtomicLong(0L)

    @Volatile private var running = true

    init {
        updateParameters(initialMbps, initialTargetMs, initialIntervalMs, initialGamePriority)
        tokens = maxBurstBytes()
    }

    fun updateParameters(mbps: Double, targetMs: Double, intervalMs: Double, gamePriority: Boolean) {
        val clampedMbps = mbps.coerceIn(0.25, 2000.0)
        val clampedTarget = targetMs.coerceIn(1.0, 50.0)
        val clampedInterval = intervalMs.coerceIn(20.0, 500.0)

        rateBytesPerSec = clampedMbps * 125_000.0
        targetNs = (clampedTarget * 1_000_000.0).toLong()
        intervalNs = (clampedInterval * 1_000_000.0).toLong()
        gamePriorityEnabled = gamePriority
    }

    private fun maxBurstBytes(): Double {
        val rate = rateBytesPerSec
        return if (isIngress) max(MTU_BYTES * 3.0, rate * 0.002)
        else max(MTU_BYTES * 4.0, rate * 0.003)
    }

    fun enqueue(
        flowHash: Int,
        byteLength: Int,
        isInteractive: Boolean,
        allowDrop: Boolean,
        action: () -> Unit
    ): Boolean {
        if (!running || byteLength <= 0) return false

        val now = System.nanoTime()
        val usePriority = gamePriorityEnabled && isInteractive
        val frame = ScheduledFrame(flowHash xor hashSeed, byteLength, usePriority, allowDrop, now, action)

        lock.withLock {
            if (!running) return false

            if (usePriority && priorityQueue.size < MAX_PRIORITY_QUEUE) {
                priorityQueue.addLast(frame)
                totalPackets.incrementAndGet()
                totalBytes.addAndGet(byteLength)
                priorityPackets.incrementAndGet()
                notEmpty.signal()
                return true
            }

            if (allowDrop && (totalPackets.get() >= MAX_GLOBAL_PACKETS || totalBytes.get() >= MAX_GLOBAL_BYTES)) {
                if (!dropFromFattestDroppableFlowLocked()) {
                    packetsDropped.incrementAndGet()
                    return false
                }
            }

            val idx = (flowHash xor hashSeed) and BUCKET_MASK
            val bucket = buckets[idx]
            bucket.queue.addLast(frame)
            bucket.byteCount += byteLength
            totalPackets.incrementAndGet()
            totalBytes.addAndGet(byteLength)

            if (bucket.state == 0) {
                bucket.state = 1
                bucket.deficit = QUANTUM_BYTES
                newFlows.addLast(idx)
                activeFlows.incrementAndGet()
            }

            notEmpty.signal()
            return true
        }
    }

    fun runLoop() {
        lastTokenNs = System.nanoTime()
        tokens = maxBurstBytes()

        while (running) {
            lock.withLock {
                while (running && totalPackets.get() == 0) {
                    notEmpty.awaitNanos(50_000_000L)
                }
            }
            if (!running) break

            val now = System.nanoTime()
            val rate = rateBytesPerSec
            val elapsedSec = (now - lastTokenNs) / 1_000_000_000.0
            lastTokenNs = now

            if (elapsedSec > 0.0) {
                tokens = min(maxBurstBytes(), tokens + elapsedSec * rate)
            }

            if (tokens < 0.0) {
                val waitNs = ((-tokens / rate) * 1_000_000_000.0).toLong()
                if (waitNs > 1_200_000L) {
                    val sleepMs = min((waitNs - 500_000L) / 1_000_000L, 15L)
                    if (sleepMs > 0) Thread.sleep(sleepMs)
                } else {
                    Thread.yield()
                }
                continue
            }

            val frame = dequeueNext(now) ?: continue
            val wireBytes = frame.byteLength + 18
            tokens -= wireBytes

            try {
                frame.action()
                bytesSent.addAndGet(wireBytes.toLong())
            } catch (_: Throwable) {
            }
        }

        clearAll()
    }

    private fun dequeueNext(now: Long): ScheduledFrame? {
        val curTargetNs = targetNs
        val curIntervalNs = intervalNs

        lock.withLock {
            if (priorityQueue.isNotEmpty()) {
                val frame = priorityQueue.removeFirst()
                totalPackets.decrementAndGet()
                totalBytes.addAndGet(-frame.byteLength)
                lastSojournNs.set(max(0L, now - frame.enqueueNs))
                return frame
            }

            while (newFlows.isNotEmpty() || oldFlows.isNotEmpty()) {
                val isNew = newFlows.isNotEmpty()
                val activeList = if (isNew) newFlows else oldFlows
                val idx = activeList.first()
                val flow = buckets[idx]

                if (flow.deficit <= 0) {
                    flow.deficit += QUANTUM_BYTES
                    activeList.removeFirst()
                    activeList.addLast(idx)
                    continue
                }

                val frame = coDelDequeueLocked(flow, now, curTargetNs, curIntervalNs)
                if (frame == null) {
                    activeList.removeFirst()
                    if (isNew) {
                        flow.state = 2
                        oldFlows.addLast(idx)
                    } else {
                        flow.state = 0
                        flow.dropping = false
                        flow.firstAboveTimeNs = 0L
                        activeFlows.decrementAndGet()
                    }
                    continue
                }

                flow.deficit -= frame.byteLength
                return frame
            }
        }
        return null
    }

    private fun coDelDequeueLocked(
        flow: FlowBucket,
        now: Long,
        curTargetNs: Long,
        curIntervalNs: Long
    ): ScheduledFrame? {
        var frame = popFromFlowLocked(flow)
        if (frame == null) {
            flow.firstAboveTimeNs = 0L
            return null
        }

        var okToDrop = evaluateSojourn(flow, frame, now, curTargetNs, curIntervalNs)
        if (!frame.allowDrop) {
            // Reliable TCP proxy frames use socket backpressure instead of mid-stream drops
            return frame
        }

        if (flow.dropping) {
            if (!okToDrop) {
                flow.dropping = false
            } else {
                while (now >= flow.dropNextNs && flow.dropping && frame != null && frame.allowDrop) {
                    packetsDropped.incrementAndGet()
                    frame = popFromFlowLocked(flow)
                    if (frame == null) {
                        flow.dropping = false
                        return null
                    }
                    okToDrop = evaluateSojourn(flow, frame, now, curTargetNs, curIntervalNs)
                    if (!okToDrop) {
                        flow.dropping = false
                    } else {
                        flow.dropCount++
                        flow.dropNextNs = controlLaw(flow.dropNextNs, flow.dropCount, curIntervalNs)
                    }
                }
            }
        } else if (okToDrop) {
            packetsDropped.incrementAndGet()
            frame = popFromFlowLocked(flow)
            flow.dropping = true
            flow.dropCount = if (flow.dropCount > 2 && (now - flow.dropNextNs) < curIntervalNs * 16) {
                flow.dropCount - 2
            } else {
                1
            }
            flow.dropNextNs = controlLaw(now, flow.dropCount, curIntervalNs)
        }

        return frame
    }

    private fun evaluateSojourn(
        flow: FlowBucket,
        frame: ScheduledFrame,
        now: Long,
        curTargetNs: Long,
        curIntervalNs: Long
    ): Boolean {
        val sojourn = max(0L, now - frame.enqueueNs)
        lastSojournNs.set(sojourn)

        if (sojourn < curTargetNs || flow.byteCount <= MTU_BYTES) {
            flow.firstAboveTimeNs = 0L
            return false
        }

        if (flow.firstAboveTimeNs == 0L) {
            flow.firstAboveTimeNs = now + curIntervalNs
            return false
        }

        return now >= flow.firstAboveTimeNs
    }

    private fun controlLaw(baseNs: Long, count: Int, curIntervalNs: Long): Long {
        val divisor = sqrt(max(1, count).toDouble())
        return baseNs + (curIntervalNs / divisor).toLong()
    }

    private fun popFromFlowLocked(flow: FlowBucket): ScheduledFrame? {
        if (flow.queue.isEmpty()) return null
        val frame = flow.queue.removeFirst()
        flow.byteCount -= frame.byteLength
        totalPackets.decrementAndGet()
        totalBytes.addAndGet(-frame.byteLength)
        return frame
    }

    private fun dropFromFattestDroppableFlowLocked(): Boolean {
        var fattestIdx = -1
        var maxBytes = -1
        for (i in 0 until BUCKET_COUNT) {
            val head = buckets[i].queue.peekFirst() ?: continue
            if (!head.allowDrop) continue
            val b = buckets[i].byteCount
            if (b > maxBytes) {
                maxBytes = b
                fattestIdx = i
            }
        }
        if (fattestIdx >= 0) {
            val victim = popFromFlowLocked(buckets[fattestIdx])
            if (victim != null) {
                packetsDropped.incrementAndGet()
                return true
            }
        }
        return false
    }

    fun clearAll() {
        lock.withLock {
            priorityQueue.clear()
            for (b in buckets) {
                b.queue.clear()
                b.byteCount = 0
                b.state = 0
                b.dropping = false
                b.firstAboveTimeNs = 0L
            }
            newFlows.clear()
            oldFlows.clear()
            totalPackets.set(0)
            totalBytes.set(0)
            activeFlows.set(0)
        }
    }

    fun stop() {
        running = false
        lock.withLock { notEmpty.signalAll() }
    }

    fun getTotalBytesSent(): Long = bytesSent.get()
    fun getTotalDropped(): Long = packetsDropped.get()
    fun getPriorityPackets(): Long = priorityPackets.get()
    fun getQueueDepth(): Int = totalPackets.get()
    fun getActiveFlows(): Int = activeFlows.get()
    fun getLastSojournMs(): Double = lastSojournNs.get() / 1_000_000.0
}
