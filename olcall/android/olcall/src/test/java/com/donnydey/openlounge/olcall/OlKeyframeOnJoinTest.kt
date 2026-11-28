package com.donnydey.openlounge.olcall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OlKeyframeOnJoinTest {
    private class FakeClock : OlKeyframeOnJoin.Clock {
        var time = 0L
        private var nextId = 0L
        private val tasks = mutableListOf<Pair<Long, Pair<Long, () -> Unit>>>()

        override fun now(): Long = time
        override fun setTimeout(fn: () -> Unit, ms: Long): OlKeyframeOnJoin.Timer {
            val id = ++nextId
            tasks += id to (time + ms to fn)
            return object : OlKeyframeOnJoin.Timer {
                override fun cancel() { tasks.removeAll { it.first == id } }
            }
        }

        fun advance(to: Long) {
            require(to >= time)
            while (true) {
                val next = tasks.filter { it.second.first <= to }.minByOrNull { it.second.first } ?: break
                tasks.remove(next)
                time = maxOf(time, next.second.first)
                next.second.second()
            }
            time = to
        }
    }

    @Test fun transportAndPeerPresenceScheduleThreeJoinKeyframesUntilFirstFrame() {
        val clock = FakeClock()
        val sent = mutableListOf<Long>()
        val scheduler = OlKeyframeOnJoin({ sent += clock.now() }, clock)
        scheduler.update(true, true)
        clock.advance(250)
        clock.advance(1300)
        scheduler.remoteFrame()
        clock.advance(6000)
        assertEquals(listOf(250L, 1300L), sent)
    }

    @Test fun noPeerMeansNoKeyframesAndPeerVideoOnRespectsSpacing() {
        val clock = FakeClock()
        val sent = mutableListOf<Long>()
        val scheduler = OlKeyframeOnJoin({ sent += clock.now() }, clock)
        scheduler.update(true, false)
        clock.advance(5000)
        assertTrue(sent.isEmpty())
        scheduler.update(true, true)
        clock.advance(5250)
        assertEquals(listOf(5250L), sent)
        scheduler.peerVideoOn()
        clock.advance(6300)
        assertEquals(listOf(5250L, 6300L), sent)
        clock.advance(6550)
        assertEquals("250 ms is inside the 1.05 s relay-spacing window", listOf(5250L, 6300L), sent)
        clock.advance(7350)
        assertEquals(listOf(5250L, 6300L, 7350L), sent)
    }

    @Test fun allThreeDelaysFireWhenNoFrameArrives() {
        val clock = FakeClock()
        val sent = mutableListOf<Long>()
        val scheduler = OlKeyframeOnJoin({ sent += clock.now() }, clock)
        scheduler.update(true, true)
        clock.advance(3000)
        assertEquals(listOf(250L, 1300L, 2400L), sent)
        clock.advance(8000)
        assertEquals(3, sent.size)
    }
}
