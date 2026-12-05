package com.openlattice.chronicle.collection.settings

import com.openlattice.chronicle.android.AndroidSensorSetting
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.HealthConnectRecordType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CollectionSettingsResolverTest {

    private fun resolver() = CollectionSettingsResolver()

    // ---- Ontology defaults ------------------------------------------------------------

    @Test
    fun noSettingResolvesEveryActiveSourceToItsDefault() {
        val resolved = resolver().resolveAll(settings = null)

        assertEquals(AndroidCollectionSource.activeSources, resolved.keys)
        resolved.forEach { (source, entry) ->
            assertEquals(ResolutionSource.SAFE_DEFAULT, entry.source)
            assertTrue(entry.valid)
            assertEquals(AndroidSourceSetting.defaultFor(source), entry.setting)
        }
    }

    @Test
    fun privacySensitiveSourcesAreNotEnabledImplicitlyByDefault() {
        val resolved = resolver().resolveAll(settings = null)

        // PHYSICAL_TELEMETRY (every android_sensor_* source) and LOCAL_PARTICIPANT_LABEL default to disabled.
        SENSOR_SOURCES.forEach { assertFalse(it.id, resolved.getValue(it).enabled) }
        assertFalse(resolved.getValue(AndroidCollectionSource.USER_IDENTIFICATION).enabled)
        // Non-sensitive operational/metadata sources default enabled.
        assertTrue(resolved.getValue(AndroidCollectionSource.USAGE_EVENTS).enabled)
        assertTrue(resolved.getValue(AndroidCollectionSource.DEVICE_LIFECYCLE).enabled)
        assertTrue(resolved.getValue(AndroidCollectionSource.UPLOAD_DIAGNOSTICS).enabled)
        assertTrue(resolved.getValue(AndroidCollectionSource.SENSOR_AVAILABILITY).enabled)
    }

    // ---- Explicit entries -------------------------------------------------------------

    @Test
    fun omittedSensorsStayAtTheirDisabledDefault() {
        // A study that lists only some sensors leaves every other sensor at its ontology default, which is off: removing
        // a sensor mid-study turns it off on already-enrolled phones.
        val kept = setOf(AndroidCollectionSource.SENSOR_ACCELEROMETER, AndroidCollectionSource.SENSOR_LIGHT)
        val resolved = resolver().resolveAll(settings = androidSettings(kept.associateWith { sourceSetting(it, enabled = true) }))

        SENSOR_SOURCES.forEach { sensor ->
            val entry = resolved.getValue(sensor)
            if (sensor in kept) {
                assertTrue("kept sensor ${sensor.id} stays enabled", entry.enabled)
                assertEquals(ResolutionSource.GENERALIZED, entry.source)
            } else {
                assertFalse("omitted sensor ${sensor.id} is off", entry.enabled)
                assertEquals(ResolutionSource.SAFE_DEFAULT, entry.source)
            }
        }
    }

    @Test
    fun explicitEntryTakesPrecedenceOverTheDefault() {
        val settings = androidSettings(mapOf(
            AndroidCollectionSource.USAGE_EVENTS to sourceSetting(AndroidCollectionSource.USAGE_EVENTS, enabled = false),
        ))
        val resolved = resolver().resolve(AndroidCollectionSource.USAGE_EVENTS, settings)

        assertEquals(ResolutionSource.GENERALIZED, resolved.source)
        assertFalse("the explicit entry wins", resolved.enabled)
    }

    @Test
    fun privacySensitiveSourceMayBeEnabledByAnExplicitOptIn() {
        val settings = androidSettings(mapOf(
            AndroidCollectionSource.SENSOR_ACCELEROMETER to sourceSetting(AndroidCollectionSource.SENSOR_ACCELEROMETER, enabled = true),
        ))
        val resolved = resolver().resolve(AndroidCollectionSource.SENSOR_ACCELEROMETER, settings)

        assertTrue(resolved.enabled)
        assertEquals(ResolutionSource.GENERALIZED, resolved.source)
        assertEquals(setOf(AndroidSensorType.accelerometer), resolved.setting.sensorPolicy?.sensors)
    }

    @Test
    fun explicitEntryGetsTheOptionsItsSourceAcceptsFilledIn() {
        // A cadence-gated source served without a cadence runs the default cadence, as the server reads it.
        val battery = AndroidCollectionSource.BATTERY
        val resolved = resolver().resolve(battery, androidSettings(mapOf(battery to AndroidSourceSetting(enabled = true))))

        assertEquals(AndroidSourceSetting.defaultFor(battery).collectionCadence, resolved.setting.collectionCadence)
        assertTrue(resolved.valid)
    }

    // ---- Options and malformed entries ------------------------------------------------

    @Test
    fun optionTheSourceDoesNotAcceptIsDroppedNotApplied() {
        // sensorPolicy belongs to android_sensor_* sources; on android_usage_events it is a field the source does not
        // take, which a reader ignores. The source still runs as the study asked.
        val withSensorPolicy = AndroidSourceSetting(
            enabled = true,
            sensorPolicy = AndroidSensorSetting(sensors = setOf(AndroidSensorType.light)),
        )
        val resolved = resolver().resolve(AndroidCollectionSource.USAGE_EVENTS,
            androidSettings(mapOf(AndroidCollectionSource.USAGE_EVENTS to withSensorPolicy)))

        assertTrue(resolved.enabled)
        assertTrue(resolved.valid)
        assertNull(resolved.setting.sensorPolicy)
        assertEquals(ResolutionSource.GENERALIZED, resolved.source)
    }

    @Test
    fun sensorPolicyNamingAnotherSensorDisablesTheSource() {
        val accelerometer = AndroidCollectionSource.SENSOR_ACCELEROMETER
        val wrongSensor = AndroidSourceSetting(
            enabled = true,
            sensorPolicy = AndroidSensorSetting(sensors = setOf(AndroidSensorType.gyroscope)),
        )
        val resolved = resolver().resolve(accelerometer, androidSettings(mapOf(accelerometer to wrongSensor)))

        assertFalse("an invalid entry never silently enables", resolved.enabled)
        assertEquals(ResolutionSource.INVALID_DISABLED, resolved.source)
        assertFalse(resolved.valid)
    }

    @Test
    fun enabledHealthConnectWithoutRecordTypesIsDisabled() {
        val health = AndroidCollectionSource.HEALTH_CONNECT
        val empty = resolver().resolve(health, androidSettings(mapOf(health to AndroidSourceSetting(enabled = true))))
        assertEquals(ResolutionSource.INVALID_DISABLED, empty.source)
        assertFalse(empty.enabled)

        val steps = AndroidSourceSetting(enabled = true, healthConnectRecordTypes = setOf(HealthConnectRecordType.STEPS))
        val withSteps = resolver().resolve(health, androidSettings(mapOf(health to steps)))
        assertTrue(withSteps.enabled)
        assertEquals(setOf(HealthConnectRecordType.STEPS), withSteps.setting.healthConnectRecordTypes)
    }

    // ---- Reserved sources -------------------------------------------------------------

    @Test
    fun resolveRejectsReservedSources() {
        for (reserved in AndroidCollectionSource.entries.filter { !it.active }) {
            try {
                resolver().resolve(reserved, settings = null)
                fail("resolve must reject reserved source ${reserved.id}")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.contains("reserved"))
            }
        }
    }

    @Test
    fun resolveAllNeverIncludesReservedSources() {
        val resolved = resolver().resolveAll(settings = null)
        AndroidCollectionSource.entries.filter { !it.active }.forEach { reserved ->
            assertFalse(resolved.containsKey(reserved))
        }
    }
}
