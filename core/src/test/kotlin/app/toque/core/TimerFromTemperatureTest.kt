package app.toque.core

import app.toque.core.kitchenos.KitchenOs
import app.toque.core.machine.EventType
import app.toque.core.machine.JobState
import app.toque.core.machine.TemperatureTable
import app.toque.core.recipes.StepMachine
import app.toque.core.recipes.StepProgram
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Étape manuelle « minuteur dès X °C » : le temps de l'étape ne compte qu'une fois le bol chaud. */
class TimerFromTemperatureTest {
    private var before = TemperatureTable.current

    @Before fun smart() { before = TemperatureTable.current; TemperatureTable.current = TemperatureTable.SMART }
    @After fun restore() { TemperatureTable.current = before }

    private val step = StepMachine(StepProgram.MANUAL, seconds = 120, speed = 1, tempC = 100, reverse = true, timerFromC = 90)

    @Test fun kitchenOsParamBecomesTimerFromTemperature() {
        val (m, _) = KitchenOs.machine(mapOf("time_s" to 120, "temp_c" to 100, "speed" to 1, "reverse" to true, "timer_from_c" to 90))
        assertEquals(90L, m!!["timerFromC"])
        val job = step.toJob("x")!!
        assertTrue(job.preheat)
        assertEquals(90, job.preheatUntilC)
        assertEquals(120_000L, job.totalMs)
        assertTrue(step.summary.contains("90 °C"))
        // Sans l'option : rien ne change.
        assertEquals(0, step.copy(timerFromC = 0).toJob("x")!!.preheatUntilC)
        assertFalse(step.copy(timerFromC = 0).toJob("x")!!.preheat)
    }

    @Test fun timerStartsOnlyOnceTheBowlIsHot() {
        val b = SmartBench().ready()
        assertTrue(b.c.startJob(step.toJob("Sauce")!!).ok)
        b.step(60_000)
        assertTrue("monte en température", b.snap.preheating)
        assertEquals("minuteur figé", 0L, b.c.elapsedMs)
        b.step(6 * 60_000L)
        assertFalse("bol chaud : ${b.board.modelTemperature}", b.snap.preheating)
        assertTrue(b.events.any { it.type == EventType.PREHEAT_DONE })
        assertTrue("minuteur parti", b.c.elapsedMs > 0)
        b.step(3 * 60_000L)
        assertEquals(JobState.FINISHED.name, b.snap.jobState)
        assertEquals("", b.snap.faultCode)
    }

    @Test fun alreadyHotStartsTheTimerAtOnce() {
        val b = SmartBench()
        b.board.startTemperature = 95.0
        b.board.reset()
        b.ready()
        assertTrue(b.c.startJob(step.toJob("Sauce")!!).ok)
        b.step(2_000)
        assertFalse(b.snap.preheating)
        assertEquals(120, b.last().seconds)
    }
}
