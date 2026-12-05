package com.openlattice.chronicle.collection.state

import org.junit.Assert.assertThrows

import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.settings.ResolutionSource
import com.openlattice.chronicle.collection.settings.ResolvedModuleSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.openlattice.chronicle.collection.settings.SENSOR_SOURCES
import com.openlattice.chronicle.collection.settings.effectiveEnabledSources
import com.openlattice.chronicle.collection.settings.androidSettings

/**
 * JVM coverage for [CollectionLoopCoordinator.retainCollectableSensors] — the hardware-aware
 * gate that drops per-sensor modules the device physically lacks before the resolved settings
 * reach [CollectionStateMachine.reconcile]. This is what makes the enrollment walkthrough, the
 * post-enrollment sync, and decision seeding all skip a study-enabled sensor a device doesn't
 * have (e.g. a Samsung-only sensor on a Pixel), so the participant is never asked to consent to
 * a sensor that can never produce data.
 */
class CollectionLoopCoordinatorSensorGatingTest {

    private fun resolved(moduleId: AndroidCollectionSource) = ResolvedModuleSetting(
        moduleId = moduleId,
        setting = AndroidSourceSetting(enabled = true),
        source = ResolutionSource.GENERALIZED,
        valid = true,
    )

    private fun resolvedMap(vararg ids: AndroidCollectionSource) =
        ids.associateWith { resolved(it) }

    private fun authoritativeSetting(
        vararg overrides: Pair<AndroidCollectionSource, AndroidSourceSetting>,
        settingsVersion: Int = 1,
    ): AndroidCollectionSettings = androidSettings(
        sources = AndroidCollectionSource.activeSources.associateWith {
            AndroidSourceSetting(enabled = false)
        } + overrides.toMap(),
        settingsVersion = settingsVersion,
    )

    @Test
    fun dropsSensorModulesAbsentFromTheDevice() {
        val map = resolvedMap(
            AndroidCollectionSource.USAGE_EVENTS,
            AndroidCollectionSource.SENSOR_ACCELEROMETER,
            AndroidCollectionSource.SENSOR_GYROSCOPE,
        )
        // The device has the accelerometer but not the Samsung grip sensor.
        val available = setOf(AndroidCollectionSource.SENSOR_ACCELEROMETER)

        val gated = CollectionLoopCoordinator.retainCollectableSensors(map, available)

        assertTrue("device-present sensor kept", gated.containsKey(AndroidCollectionSource.SENSOR_ACCELEROMETER))
        assertFalse("device-absent sensor dropped", gated.containsKey(AndroidCollectionSource.SENSOR_GYROSCOPE))
    }

    @Test
    fun leavesEveryNonSensorModuleUntouched() {
        val nonSensors = listOf(
            AndroidCollectionSource.USAGE_EVENTS,
            AndroidCollectionSource.DEVICE_LIFECYCLE,
            AndroidCollectionSource.USER_IDENTIFICATION,
            AndroidCollectionSource.BATTERY,
        )
        val map = nonSensors.associateWith { resolved(it) }

        // Even with NO sensors available, non-sensor modules pass through unchanged.
        val gated = CollectionLoopCoordinator.retainCollectableSensors(map, emptySet())

        assertEquals(map.keys, gated.keys)
    }

    @Test
    fun emptyAvailabilityDropsAllSensorModulesButKeepsTheRest() {
        val map = resolvedMap(
            AndroidCollectionSource.USAGE_EVENTS,
            AndroidCollectionSource.SENSOR_ACCELEROMETER,
            AndroidCollectionSource.SENSOR_LIGHT,
            AndroidCollectionSource.SENSOR_GYROSCOPE,
        )

        val gated = CollectionLoopCoordinator.retainCollectableSensors(map, emptySet())

        assertEquals(setOf(AndroidCollectionSource.USAGE_EVENTS), gated.keys)
    }

    @Test
    fun keepsEverySensorWhenTheWholeCatalogIsPresent() {
        val map = SENSOR_SOURCES.associateWith { resolved(it) } +
            mapOf(AndroidCollectionSource.USAGE_EVENTS to resolved(AndroidCollectionSource.USAGE_EVENTS))

        val gated = CollectionLoopCoordinator.retainCollectableSensors(
            map,
            SENSOR_SOURCES,
        )

        assertEquals(map.keys, gated.keys)
    }

    @Test
    fun enrollmentPartitionsEnabledModulesWithoutCallingAbsentHardwareDeclined() {
        val fetched = authoritativeSetting(
            AndroidCollectionSource.USAGE_EVENTS to AndroidSourceSetting(enabled = true, required = true),
            AndroidCollectionSource.SENSOR_ACCELEROMETER to
                AndroidSourceSetting(enabled = true, required = true),
            AndroidCollectionSource.SENSOR_GYROSCOPE to
                AndroidSourceSetting(enabled = true, required = true),
            AndroidCollectionSource.BATTERY to AndroidSourceSetting(enabled = true),
            AndroidCollectionSource.SENSOR_LIGHT to AndroidSourceSetting(enabled = false),
            settingsVersion = 17,
        )

        val partition = enrollmentModulePartition(
            fetched = fetched,
            availableSensorModules = setOf(AndroidCollectionSource.SENSOR_ACCELEROMETER),
            accepted = setOf(
                AndroidCollectionSource.USAGE_EVENTS,
                AndroidCollectionSource.SENSOR_ACCELEROMETER,
            ),
            declined = setOf(AndroidCollectionSource.BATTERY),
        )

        assertEquals(
            setOf(AndroidCollectionSource.SENSOR_GYROSCOPE),
            partition.unavailable,
        )
        assertFalse(partition.declined.contains(AndroidCollectionSource.SENSOR_GYROSCOPE))
        assertEquals(
            fetched.effectiveEnabledSources(),
            partition.accepted + partition.declined + partition.unavailable,
        )
        assertEquals(17, partition.settingsVersion)
    }

    @Test
    fun enrollmentIncludesEnabledOperationalModulesCoveredByStudyDisclosure() {
        val fetched = androidSettings()
        val enabled = fetched.effectiveEnabledSources()
        val participantControlled = enabled.intersect(CollectionStateMachine.ACK_GATED_MODULES)
        val operational = enabled - CollectionStateMachine.ACK_GATED_MODULES

        val partition = enrollmentModulePartition(
            fetched = fetched,
            availableSensorModules = emptySet(),
            accepted = participantControlled,
            declined = emptySet(),
        )

        assertTrue("default manifest must exercise operational evidence", operational.isNotEmpty())
        assertTrue(partition.accepted.containsAll(operational))
        assertEquals(enabled, partition.accepted + partition.declined + partition.unavailable)
    }

    @Test
    fun enrollmentEvidenceExcludesAReservedModule() {
        val fetched = authoritativeSetting(
            AndroidCollectionSource.LOCATION to AndroidSourceSetting(enabled = true),
        )

        val partition = enrollmentModulePartition(
            fetched = fetched,
            availableSensorModules = emptySet(),
            accepted = emptySet(),
            declined = emptySet(),
        )

        assertFalse(AndroidCollectionSource.LOCATION in partition.accepted)
        assertFalse(AndroidCollectionSource.LOCATION in partition.declined)
        assertFalse(AndroidCollectionSource.LOCATION in partition.unavailable)
    }

    @Test
    fun enrollmentPartitionRejectsAnEnabledModuleMissingFromAllThreeSets() {
        assertThrows(IllegalArgumentException::class.java) {
            enrollmentModulePartition(
                fetched = authoritativeSetting(
                    AndroidCollectionSource.USAGE_EVENTS to AndroidSourceSetting(enabled = true),
                ),
                availableSensorModules = emptySet(),
                accepted = emptySet(),
                declined = emptySet(),
            )
        }
    }

    @Test
    fun enrollmentPartitionRejectsDecliningARequiredAvailableModule() {
        assertThrows(IllegalArgumentException::class.java) {
            enrollmentModulePartition(
                fetched = authoritativeSetting(
                    AndroidCollectionSource.SENSOR_ACCELEROMETER to
                        AndroidSourceSetting(enabled = true, required = true),
                ),
                availableSensorModules = setOf(AndroidCollectionSource.SENSOR_ACCELEROMETER),
                accepted = emptySet(),
                declined = setOf(AndroidCollectionSource.SENSOR_ACCELEROMETER),
            )
        }
    }
}
