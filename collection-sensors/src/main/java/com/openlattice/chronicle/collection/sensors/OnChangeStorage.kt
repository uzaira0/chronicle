package com.openlattice.chronicle.collection.sensors

import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.generated.CollectionDefaultValues
import java.util.concurrent.TimeUnit

/**
 * Which always-armed sensors are stored on change, and how often at most (user ruling 2026-12-02). Light, proximity and
 * screen orientation report a value, and Android delivers them far faster than it changes: a test tablet's light sensor
 * gave about 10 Hz with 95 % repeats, 80 % of all rows. Step counter and tilt detector report one event per step or
 * tilt (a tilt always reads 1.0), so every event of theirs is kept.
 */
public object OnChangeStoragePolicy {
    /** Stored readings per second at most, for a study that names no rate of its own. */
    private val DEFAULT_MAX_RATE_HZ = mapOf(
        AndroidSensorType.light to 1,
        // Near/far flips faster than this are not a hand or a face.
        AndroidSensorType.proximity to 5,
        AndroidSensorType.screenOrientation to 1,
    )

    /** An unchanged reading is still stored this often, so a live, quiet sensor is visible in the data. */
    public val HEARTBEAT_NANOS: Long = TimeUnit.SECONDS.toNanos(60)

    /**
     * The cap for [sensorType], or null when every event of it is stored. The study's per-sensor `samplingRateHz` sets it;
     * the study form writes the generic default ([CollectionDefaultValues.SENSOR_RATE_HZ]) for a sensor the researcher
     * left alone, and that value keeps this sensor's own default instead.
     */
    public fun maxRateHz(sensorType: AndroidSensorType, studyRateHz: Int): Int? {
        val default = DEFAULT_MAX_RATE_HZ[sensorType] ?: return null
        return if (studyRateHz == CollectionDefaultValues.SENSOR_RATE_HZ || studyRateHz <= 0) default else studyRateHz
    }
}

/**
 * Stores an on-change sensor's reading only when its value changes, at most once per [minIntervalNanos] of event time,
 * plus an unchanged reading that arrives [heartbeatNanos] or more after the last stored one. Nothing is stored that the
 * sensor did not send: one that sends no events while its value holds (the API 36 emulator's light sensor) leaves no
 * heartbeat rows. A change that arrives before its slot is held, replaced by any later
 * change, and stored when the slot opens, so the sensor's last value is never lost to the cap. Every stored reading keeps
 * its own capture time and exact values (compared bit for bit, so -0.0 and 0.0 differ). Not thread-safe: the gateway
 * calls it on the thread Android delivers sensor events on.
 */
internal class OnChangeSampleFilter(
    private val minIntervalNanos: Long,
    private val heartbeatNanos: Long = OnChangeStoragePolicy.HEARTBEAT_NANOS,
) {
    class Reading(val values: FloatArray, val accuracy: Int, val elapsedNanos: Long)

    private var stored: FloatArray? = null
    private var storedAtNanos = Long.MIN_VALUE
    private var nextSlotNanos = Long.MIN_VALUE
    private var held: Reading? = null

    /** The readings to store now for [reading], oldest first: a held change whose slot has opened, then [reading]. */
    fun offer(reading: Reading): List<Reading> {
        val out = mutableListOf<Reading>()
        if (reading.elapsedNanos >= nextSlotNanos) flushDue(reading.elapsedNanos)?.let(out::add)
        val changed = !reading.values.contentEquals(stored)
        when {
            reading.elapsedNanos < nextSlotNanos -> held = reading.takeIf { changed }
            changed || reading.elapsedNanos - storedAtNanos >= heartbeatNanos -> out += store(reading, reading.elapsedNanos)
        }
        return out
    }

    /** The held change, once its slot has opened at [nowNanos]. */
    fun flushDue(nowNanos: Long): Reading? {
        val due = held?.takeIf { nowNanos >= nextSlotNanos } ?: return null
        return store(due, nextSlotNanos)
    }

    /** When the held change's slot opens, or null when nothing is held. */
    fun heldUntilNanos(): Long? = held?.let { nextSlotNanos }

    private fun store(reading: Reading, slotNanos: Long): Reading {
        stored = reading.values
        storedAtNanos = reading.elapsedNanos
        nextSlotNanos = if (slotNanos > Long.MAX_VALUE - minIntervalNanos) Long.MAX_VALUE else slotNanos + minIntervalNanos
        held = null
        return reading
    }
}
