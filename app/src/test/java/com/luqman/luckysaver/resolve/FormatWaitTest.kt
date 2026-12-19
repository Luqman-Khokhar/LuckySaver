package com.luqman.luckysaver.resolve

import org.junit.Assert.assertEquals
import org.junit.Test

class FormatWaitTest {
    @Test fun seconds() = assertEquals("12s", formatWait(12_000))
    @Test fun minutesAndSeconds() = assertEquals("4m 3s", formatWait(243_000))
    @Test fun hoursAndMinutes() = assertEquals("1h 5m", formatWait(3_900_000))
    @Test fun exactlyOneHour() = assertEquals("1h 0m", formatWait(3_600_000))
    @Test fun negativeClampsToZero() = assertEquals("0s", formatWait(-5_000))
}
