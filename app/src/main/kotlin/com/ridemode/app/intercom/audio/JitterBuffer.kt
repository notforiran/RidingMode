package com.ridemode.app.intercom.audio

import java.util.TreeMap

sealed interface JitterPop {
    data class Frame(val frame: AudioFrame) : JitterPop
    data object Plc : JitterPop
    data object Silence : JitterPop
}

/**
 * Audio jitter buffer (§8.5):
 * - Target depth: 3 frames (60 ms) before starting playout after reset/underrun.
 * - Max depth: 10 frames (200 ms); overflow drops oldest frames down to target.
 * - Underrun: emits up to 2 PLC frames, then Silence.
 */
class JitterBuffer(
    private val targetDepth: Int = 3,
    private val maxDepth: Int = 10,
    private val maxPlcFrames: Int = 2,
    private val onOverflowDrop: (droppedCount: Int) -> Unit = {},
    private val onUnderrun: () -> Unit = {},
) {
    private val lock = Any()
    private val queue = TreeMap<Long, AudioFrame>()
    private var priming = true
    private var consecutivePlc = 0
    private var nextExpectedSeq: Long? = null

    var totalDrops: Long = 0L
        private set
    var totalUnderruns: Long = 0L
        private set

    fun push(frame: AudioFrame) {
        var dropped = 0
        synchronized(lock) {
            val expected = nextExpectedSeq
            if (expected != null && frame.seq < expected) {
                // Late frame already passed by playout.
                return
            }
            queue[frame.seq] = frame
            if (queue.size > maxDepth) {
                while (queue.size > targetDepth) {
                    val firstKey = queue.firstKey()
                    queue.remove(firstKey)
                    dropped++
                }
                nextExpectedSeq = queue.firstKey()
                totalDrops += dropped
            }
        }
        if (dropped > 0) onOverflowDrop(dropped)
    }

    fun pop(): JitterPop {
        var underrunHappened = false
        val result: JitterPop = synchronized(lock) {
            if (priming) {
                if (queue.size < targetDepth) {
                    return@synchronized JitterPop.Silence
                }
                priming = false
                nextExpectedSeq = queue.firstKey()
            }

            val expected = nextExpectedSeq ?: queue.firstKey()
            val exact = queue.remove(expected)
            if (exact != null) {
                nextExpectedSeq = expected + 1
                consecutivePlc = 0
                JitterPop.Frame(exact)
            } else if (queue.isNotEmpty() && queue.firstKey() > expected && queue.size > targetDepth) {
                // Skip ahead cleanly if buffer already holds enough future frames.
                val nextKey = queue.firstKey()
                val f = queue.remove(nextKey)!!
                nextExpectedSeq = nextKey + 1
                consecutivePlc = 0
                JitterPop.Frame(f)
            } else {
                // Underrun / missing packet
                underrunHappened = true
                totalUnderruns++
                nextExpectedSeq = expected + 1
                if (consecutivePlc < maxPlcFrames) {
                    consecutivePlc++
                    JitterPop.Plc
                } else {
                    priming = true
                    JitterPop.Silence
                }
            }
        }
        if (underrunHappened) onUnderrun()
        return result
    }

    fun depth(): Int = synchronized(lock) { queue.size }

    fun reset() {
        synchronized(lock) {
            queue.clear()
            priming = true
            consecutivePlc = 0
            nextExpectedSeq = null
        }
    }
}
