package app.toque.core

import app.toque.core.timer.KitchenTimers
import app.toque.core.timer.KitchenTimers.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KitchenTimersTest {
    private var now = 10_000L
    private val timers = KitchenTimers { now }

    @Test fun severalTimersRunAndRingIndependently() {
        val a = timers.add(60_000)!!
        now += 10_000
        val b = timers.add(30_000)!!
        assertEquals(listOf(1, 2), timers.timers.map { it.number })
        assertEquals(50_000, a.remainingMs(now))
        assertEquals(b, timers.next())
        now += 29_999
        assertTrue(timers.tick().isEmpty())
        now += 1
        assertEquals(listOf(b), timers.tick())
        assertEquals(State.RINGING, b.state)
        assertEquals(State.RUNNING, a.state)
        assertTrue(timers.tick().isEmpty())
        assertEquals(b, timers.next())
        assertEquals(listOf(b), timers.silence())
        assertEquals(State.READY, b.state)
        assertEquals(30_000, b.remainingMs(now))
        now += 20_000
        assertEquals(listOf(a), timers.tick())
    }

    @Test fun pauseKeepsTheRemainingTime() {
        val t = timers.add(60_000)!!
        now += 15_000
        timers.pause(t.id)
        now += 100_000
        assertEquals(45_000, t.remainingMs(now))
        assertTrue(timers.tick().isEmpty())
        timers.toggle(t.id)
        now += 45_000
        assertEquals(listOf(t), timers.tick())
    }

    @Test fun resetRemoveAndNumbering() {
        val a = timers.add(60_000)!!
        val b = timers.add(60_000, start = false)!!
        assertEquals(State.READY, b.state)
        now += 30_000
        timers.reset(a.id)
        assertEquals(State.READY, a.state)
        assertEquals(60_000, a.remainingMs(now))
        timers.remove(a.id)
        assertEquals(1, timers.add(10_000)!!.number) // le numéro libéré resservira
        assertNull(timers.add(0))
        repeat(10) { timers.add(1_000) }
        assertEquals(KitchenTimers.MAX, timers.timers.size)
        assertNull(timers.add(1_000))
    }
}
