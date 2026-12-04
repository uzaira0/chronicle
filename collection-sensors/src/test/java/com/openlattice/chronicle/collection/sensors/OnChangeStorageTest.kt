package com.openlattice.chronicle.collection.sensors

import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.generated.CollectionDefaultValues
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A test tablet's light sensor arrived at about 10 Hz with 95 % repeated values, 80 % of all rows (about 36,000 an
 * hour). On-change sensors now keep a reading when its value changes, at most at their cap, plus a 60 s heartbeat.
 */
class OnChangeStorageTest {
    private val second = TimeUnit.SECONDS.toNanos(1)
    private fun reading(lux: Float, at: Long) = OnChangeSampleFilter.Reading(floatArrayOf(lux), 3, at)

    @Test fun `light defaults to one stored reading a second and a study rate raises or lowers it`() {
        val generic = CollectionDefaultValues.SENSOR_RATE_HZ
        assertEquals(1, OnChangeStoragePolicy.maxRateHz(AndroidSensorType.light, generic))
        assertEquals(1, OnChangeStoragePolicy.maxRateHz(AndroidSensorType.screenOrientation, generic))
        assertEquals(5, OnChangeStoragePolicy.maxRateHz(AndroidSensorType.proximity, generic))
        assertEquals(10, OnChangeStoragePolicy.maxRateHz(AndroidSensorType.light, 10))
        assertEquals(2, OnChangeStoragePolicy.maxRateHz(AndroidSensorType.proximity, 2))
        // One event per step or tilt: every event is kept.
        assertNull(OnChangeStoragePolicy.maxRateHz(AndroidSensorType.stepCounter, generic))
        assertNull(OnChangeStoragePolicy.maxRateHz(AndroidSensorType.tiltDetector, generic))
        assertNull(OnChangeStoragePolicy.maxRateHz(AndroidSensorType.accelerometer, generic))
    }

    @Test fun `ten hertz with ninety five percent repeats stores each change at most once a second`() {
        val filter = OnChangeSampleFilter(second)
        val stored = mutableListOf<OnChangeSampleFilter.Reading>()
        // An hour at 10 Hz: the value changes on every twentieth event.
        for (i in 0 until 36_000) stored += filter.offer(reading((i / 20).toFloat(), i * second / 10))

        assertTrue("stored ${stored.size}", stored.size in 1_790..1_810)
        val gaps = stored.zipWithNext { a, b -> b.elapsedNanos - a.elapsedNanos }
        assertTrue(gaps.all { it >= second })
        assertEquals("every stored reading is a change", stored.size, stored.map { it.values[0] }.distinct().size)
    }

    @Test fun `a change faster than the cap is held and stored when its slot opens with its own time`() {
        val filter = OnChangeSampleFilter(second)
        assertEquals(1, filter.offer(reading(100f, 0)).size)
        assertTrue(filter.offer(reading(200f, second / 10)).isEmpty())
        assertTrue(filter.offer(reading(50f, second / 5)).isEmpty())
        assertEquals(second, filter.heldUntilNanos())
        assertNull("not before its slot", filter.flushDue(second - 1))

        // The sensor went quiet at 50 lx: its last value still reaches storage, stamped when it was read.
        val held = filter.flushDue(second)!!
        assertEquals(50f, held.values[0])
        assertEquals(second / 5, held.elapsedNanos)
        assertNull(filter.heldUntilNanos())
    }

    @Test fun `a held change is stored before the next reading that opens its slot`() {
        val filter = OnChangeSampleFilter(second)
        filter.offer(reading(100f, 0))
        filter.offer(reading(200f, second / 2))
        val next = filter.offer(reading(300f, second + 1))
        assertEquals(listOf(200f), next.map { it.values[0] })
        // 300 lx arrived inside the slot the held change just took, so it waits for the next one.
        assertEquals(listOf(300f), filter.offer(reading(300f, 2 * second)).map { it.values[0] })
    }

    @Test fun `a quiet unchanged sensor is stored once a minute`() {
        val filter = OnChangeSampleFilter(second)
        val stored = (0..1_200).flatMap { filter.offer(reading(7f, it * second / 10)) }
        assertEquals(listOf(0L, 60 * second, 120 * second), stored.map { it.elapsedNanos })
    }

    @Test fun `values are compared exactly so negative zero is a change and is kept as captured`() {
        val filter = OnChangeSampleFilter(second)
        filter.offer(reading(0f, 0))
        val stored = filter.offer(reading(-0f, 2 * second)).single()
        assertEquals((-0f).toRawBits(), stored.values[0].toRawBits())
    }
}
