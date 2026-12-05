package com.openlattice.chronicle.collection.capability

import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.DeviceCollectionCapability
import com.openlattice.chronicle.collection.settings.SENSOR_SOURCES
import com.openlattice.chronicle.collection.settings.androidSettings
import com.openlattice.chronicle.collection.settings.sourceSetting
import com.openlattice.chronicle.collection.state.enrollmentModulePartition
import com.openlattice.chronicle.collection.state.validateEnrollmentModulePartition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Which sources this artifact collects comes from the generated flavour registry (approved-module-registry.json, made
 * from the ontology's `flavours`), and what it may report unavailable from the ontology's `deviceDependent`. Runs under
 * every flavour's unit test task.
 */
class FlavourSourceContractTest {
    private val channel = DistributionChannel.current()

    /** A study enabling exactly [enabled]: every other active source is off. */
    private fun onlyEnabled(vararg enabled: AndroidCollectionSource) = androidSettings(
        AndroidCollectionSource.activeSources.associateWith { AndroidSourceSetting(enabled = false) } +
            enabled.associateWith { sourceSetting(it, enabled = true) },
    )

    @Test
    fun theAcknowledgedFlavourIsThisBuildsFlavour() {
        assertEquals(BuildConfig.FLAVOR, channel.flavour.name)
    }

    /** Reserved sources are refused for every flavour by requireSupportedCollectionPolicies, apart from this registry. */
    @Test
    fun thisBuildCollectsExactlyTheActiveSourcesTheOntologyListsForItsFlavour() {
        AndroidCollectionSource.activeSources.forEach { source ->
            assertEquals(
                "${source.id} on the ${channel.flavour.name} build",
                DeviceCollectionCapability.collects(channel.flavour, source),
                DistributionModulePolicy.supports(channel, source),
            )
        }
    }

    /** The enrollment partition finds unavailable sources by sensor availability, which covers every device-dependent one. */
    @Test
    fun everyDeviceDependentSourceIsASensorSource() {
        val deviceDependent = AndroidCollectionSource.entries.filterTo(linkedSetOf()) { it.active && it.deviceDependent }
        assertTrue("device-dependent sources $deviceDependent", SENSOR_SOURCES.containsAll(deviceDependent))
    }

    @Test
    fun aDeviceDependentSourceThePhoneLacksIsReportedUnavailable() {
        val sensor = SENSOR_SOURCES.firstOrNull { DistributionModulePolicy.supports(channel, it) && it.deviceDependent }
        assumeTrue("the ${channel.flavour.name} build collects no device-dependent source", sensor != null)
        val fetched = onlyEnabled(AndroidCollectionSource.USAGE_EVENTS, sensor!!)

        val partition = enrollmentModulePartition(fetched, availableSensorModules = emptySet(),
            accepted = setOf(AndroidCollectionSource.USAGE_EVENTS), declined = emptySet())

        assertEquals(setOf(sensor), partition.unavailable)
        assertTrue(AndroidCollectionSource.USAGE_EVENTS in partition.accepted)
    }

    @Test
    fun aSourceThisBuildCollectsOnEveryPhoneIsNeverUnavailable() {
        val usage = AndroidCollectionSource.USAGE_EVENTS
        assumeTrue(DistributionModulePolicy.supports(channel, usage) && !usage.deviceDependent)
        val fetched = onlyEnabled(usage)

        assertThrows(IllegalArgumentException::class.java) {
            validateEnrollmentModulePartition(fetched, accepted = emptySet(), declined = emptySet(), unavailable = setOf(usage))
        }
    }
}
