package com.phuc.kinox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSettingTest {
    @Test fun playbackSpeedSupportsPreciseStepsAndEndpoints() {
        val rate = PlayerSetting.RATE
        assertEquals(25, rate.valueAt(0))
        assertEquals(300, rate.valueAt(rate.maxProgress))
        assertEquals(105, rate.normalized(PlayerSetting.rateUnits(1.05f)))
        assertEquals(110, rate.normalized(PlayerSetting.rateUnits(1.10f)))
        assertEquals("1.05x", rate.format(105))
        assertEquals("3.00x", rate.format(300))
        assertEquals(100, rate.normalized(PlayerSetting.rateUnits(Float.NaN)))
        for (value in 25..300 step 5)
            assertEquals(value, rate.valueAt(rate.progressOf(value)))
    }

    @Test fun choicesAreBoundedAndPresetsAreReachable() {
        for (setting in PlayerSetting.values()) {
            assertEquals(setting.min, setting.normalized(Int.MIN_VALUE))
            assertEquals(setting.max, setting.normalized(Int.MAX_VALUE))
            assertTrue(setting.presets.all { setting.normalized(it) == it })
        }
        assertEquals(150, PlayerSetting.HOLD.normalized(100))
        assertEquals(90, PlayerSetting.SEEK.normalized(120))
        assertEquals("Tắt", PlayerSetting.TIMER.format(0))
        assertEquals(120, PlayerSetting.TIMER.valueAt(PlayerSetting.TIMER.maxProgress))
    }
}
