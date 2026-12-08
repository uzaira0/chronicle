package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.settings.ResolutionSource
import com.openlattice.chronicle.collection.settings.ResolvedModuleSetting
import com.openlattice.chronicle.collection.settings.androidSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionLoopCoordinatorSensorGatingTest {
    @Test
    fun requestedAvailabilityDrivesEnrollmentAndSettingsForEverySource() {
        val disabled = AndroidCollectionSource.entries.associateWith { AndroidSourceSetting(enabled = false) }
        val settingsCases = listOf(
            AndroidSourceSetting(enabled = false),
            AndroidSourceSetting(enabled = true),
            AndroidSourceSetting(enabled = true, required = true),
        )
        for (source in AndroidCollectionSource.entries) {
            for (setting in settingsCases) {
                for (canCollect in listOf(false, true)) {
                    val fetched = androidSettings(sources = disabled + (source to setting))
                    assertAvailability(fetched, source, setting, canCollect)
                }
            }
        }
    }

    private fun assertAvailability(
        fetched: AndroidCollectionSettings,
        source: AndroidCollectionSource,
        setting: AndroidSourceSetting,
        canCollect: Boolean,
    ) {
        val label = "$source enabled=${setting.enabled} required=${setting.required} collectable=$canCollect"
        val unavailable = unavailableCollectionSources(fetched) { it == source && canCollect }
        val expected = if (setting.enabled && !canCollect) mapOf(source to setting.required) else emptyMap()
        assertEquals(label, expected, unavailable)
        val canEnroll = unavailable.values.none { it }
        val accepted = if (setting.enabled && canCollect) setOf(source) else emptySet()
        if (canEnroll) {
            val partition = validateEnrollmentModulePartition(fetched, accepted, emptySet(), unavailable.keys)
            assertEquals(label, accepted, partition.accepted)
            assertEquals(label, unavailable.keys, partition.unavailable)
            if (setting.enabled && !setting.required && canCollect) {
                val declined = validateEnrollmentModulePartition(fetched, emptySet(), setOf(source), emptySet())
                assertEquals(label, setOf(source), declined.declined)
            }
        } else {
            assertTrue(label, setting.required && !canCollect)
        }
        assertCollectionState(source, setting, canCollect, unavailable, label)
    }

    private fun assertCollectionState(
        source: AndroidCollectionSource,
        setting: AndroidSourceSetting,
        canCollect: Boolean,
        unavailable: Map<AndroidCollectionSource, Boolean>,
        label: String,
    ) {
        val resolved = if (canCollect && source.active) mapOf(source to ResolvedModuleSetting(
            source, setting, ResolutionSource.GENERALIZED, valid = true,
        )) else emptyMap()
        val state = CollectionStateMachine.reconcile(emptyMap(), resolved, 8, unavailable)
            .singleOrNull()?.newState
        assertEquals(label, unavailable.isNotEmpty(), state?.unavailable == true)
        assertFalse(label, state?.collectsWhenEnrolled == true)
        assertFalse(label, state?.requiredAndDeclined == true)
        if (unavailable.isNotEmpty()) {
            assertEquals(label, setting.required, state!!.requiredApplied)
            assertFalse(label, state.requiredButNotAccepted)
        }
        if (!setting.enabled) assertTrue(label, state == null || state.phase == CollectionModulePhase.INACTIVE)
    }
}
