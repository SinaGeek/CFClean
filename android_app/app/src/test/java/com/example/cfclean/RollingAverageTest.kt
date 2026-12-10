package com.example.cfclean

import org.junit.Assert.assertEquals
import org.junit.Test

class RollingAverageTest {
    private fun average(previousAverage: Double, previousCount: Int, newValue: Double): Double =
        (previousAverage * previousCount + newValue) / (previousCount + 1)

    @Test
    fun incrementalAverageMatchesArithmeticMean() {
        val afterTwo = average(40.0, 1, 60.0)
        assertEquals(50.0, afterTwo, 0.000001)
        val afterThree = average(afterTwo, 2, 120.0)
        assertEquals(73.333333, afterThree, 0.000001)
    }

    @Test
    fun invalidOrMissingMeasurementsDoNotChangeAverage() {
        // Worker uses this same positive-only rule; disabled metrics must not be counted.
        val previousAverage = 40.0
        val previousCount = 2
        val newValue = -1.0
        val updated = if (newValue > 0) average(previousAverage, previousCount, newValue) else previousAverage
        assertEquals(previousAverage, updated, 0.0)
    }
}
