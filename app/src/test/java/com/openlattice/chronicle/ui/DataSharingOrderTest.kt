package com.openlattice.chronicle.ui

import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.HealthConnectRecordType
import com.openlattice.chronicle.collection.settings.ResolutionSource
import com.openlattice.chronicle.collection.settings.ResolvedModuleSetting
import com.openlattice.chronicle.collection.state.CollectionModuleState
import com.openlattice.chronicle.collection.state.CollectionStateMachine
import com.openlattice.chronicle.collection.state.ConsentPlan
import org.junit.Assert.assertEquals
import org.junit.Test

class DataSharingOrderTest {
    @Test fun eightRequiredTypesFollowTheEnrollmentScreensEvenAfterAnUnorderedRead() {
        val preset = listOf(
            AndroidCollectionSource.USAGE_EVENTS,
            AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS,
            AndroidCollectionSource.DEVICE_LIFECYCLE,
            AndroidCollectionSource.USER_IDENTIFICATION,
            AndroidCollectionSource.UPLOAD_DIAGNOSTICS,
            AndroidCollectionSource.BATTERY,
            AndroidCollectionSource.CONNECTIVITY,
            AndroidCollectionSource.DEVICE_SETTINGS,
        )
        val sharing = checkPlan(preset.toSet(), preset.toSet())
        assertEquals(preset, sharing.sections.first.map { it.moduleId })
        assertEquals(emptyList<CollectionModuleState>(), sharing.sections.second)
    }

    @Test fun requiredSensorsStayAheadOfOptionalAppTypesAcrossTheSectionBoundary() {
        val all = CollectionStateMachine.ACK_GATED_MODULES
        val required = setOf(AndroidCollectionSource.BATTERY, AndroidCollectionSource.SENSOR_ACCELEROMETER)
        val sharing = checkPlan(all, required)
        assertEquals(required.toList(), sharing.sections.first.map { it.moduleId })
        assertEquals(AndroidCollectionSource.USAGE_EVENTS, sharing.sections.second.first().moduleId)
        val missing = SharingSections(sharing.allStates, sensorStatusAvailable = false)
        assertEquals(false, missing.byRequirement)
        assertEquals(sharing.sections.first.size + sharing.sections.second.size,
            missing.sections.first.size + missing.sections.second.size)
        assertEquals(true, missing.sections.second.all { it.moduleId.sensorType != null })
        checkPlan(all, emptySet())
        checkPlan(all, all)
    }

    @Test fun unavailableRowsAreRetainedButDisabledAndNonChoiceTypesStayHidden() {
        val missing = CollectionModuleState.initial(AndroidCollectionSource.SENSOR_ACCELEROMETER).copy(unavailable = true)
        val reminder = CollectionModuleState.initial(AndroidCollectionSource.QUESTIONNAIRE).copy(serverEnabled = true)
        val inactive = CollectionModuleState.initial(AndroidCollectionSource.DEVICE_SETTINGS)
        val sharing = SharingSections(listOf(missing, reminder, inactive))
        assertEquals(listOf(missing), sharing.sections.first + sharing.sections.second)
    }

    private fun checkPlan(enabled: Set<AndroidCollectionSource>, required: Set<AndroidCollectionSource>): SharingSections {
        val resolved = AndroidCollectionSource.activeSources.associateWith { id ->
            ResolvedModuleSetting(
                id, AndroidSourceSetting(enabled = id in enabled, required = id in required),
                ResolutionSource.GENERALIZED, valid = true,
            )
        }
        val transitions = CollectionStateMachine.reconcile(emptyMap(), resolved, settingVersion = 7)
        val plan = ConsentPlan.fromTransitions(transitions, setOf(HealthConnectRecordType.STEPS))
        val sharing = SharingSections(transitions.map { it.newState }.reversed())
        val rows = sharing.sections.first + sharing.sections.second
        assertEquals(enabled.size, rows.size)
        assertEquals(plan.orderedModules, rows.map { it.moduleId })
        return sharing
    }
}
