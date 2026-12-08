package app.toque.core

import app.toque.core.kitchenos.KitchenOs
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
        assertTrue(step.waitsForHeat)
        assertTrue(step.summary.contains("90 °C"))
        assertFalse(step.copy(tempC = 0).waitsForHeat)
    }

    @Test fun heatUpJobLeavesRoomForHeating() {
        val j = step.heatUpJob("x")!!
        assertEquals(120_000L + StepMachine.HEAT_UP_MAX_MS, j.totalMs)
        assertEquals(j.totalMs, j.phases.single().durationMs)
        assertTrue(app.toque.core.machine.SafetyPolicy.checkJob(j, null).isEmpty())
        // Sans l'option : le programme habituel.
        assertEquals(120_000L, step.copy(timerFromC = 0).heatUpJob("x")!!.totalMs)
    }
}
