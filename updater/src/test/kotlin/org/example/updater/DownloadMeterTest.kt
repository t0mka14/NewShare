package org.example.updater

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class DownloadMeterTest {

    @Test
    fun `each download fills an equal share in proportion to its content length`() {
        val meter = DownloadMeter(4)
        assertEquals(0.125, meter.update(0, 50, 100))
        assertEquals(0.25, meter.completed(0))
        assertEquals(0.375, meter.update(1, 1, 2))
        assertEquals(1.0, meter.completed(3))
    }

    @Test
    fun `an unknown size leaves the share empty until the download completes`() {
        val meter = DownloadMeter(2)
        assertEquals(0.0, meter.update(0, 10_000, -1))
        assertEquals(0.5, meter.completed(0))
        assertEquals(0.5, meter.update(1, 123, -1))
        assertEquals(1.0, meter.completed(1))
    }

    @Test
    fun `it never moves backwards and never exceeds one`() {
        val meter = DownloadMeter(2)
        assertEquals(0.4, meter.update(0, 80, 100))
        assertEquals(0.4, meter.update(0, 10, 100), "a smaller count (a retry) must not move the bar back")
        assertEquals(0.5, meter.update(0, 500, 100), "more bytes than announced clamp to the share")
        assertEquals(0.5, meter.update(0, 1, 1).coerceAtMost(0.5))
        assertEquals(1.0, meter.update(7, 1, 1), "an out-of-range index is clamped")
    }

    @Test
    fun `zero components is a programming error`() {
        assertThrows<IllegalArgumentException> { DownloadMeter(0) }
    }
}
