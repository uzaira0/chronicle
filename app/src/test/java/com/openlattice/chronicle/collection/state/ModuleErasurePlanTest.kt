package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.collection.AndroidCollectionSource
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Each case asserts the [ModuleErasure] the coordinator runs when the participant declines a module,
 * so the local erase target is verified as pure JVM logic.
 */
class ModuleErasurePlanTest {

    // Declining battery_telemetry clears its dedicated battery_samples queue.
    @Test
    fun discardBatteryClearsBatterySamples() {
        assertEquals(
            ModuleErasure.ClearDedicated(ModuleQueue.BATTERY_SAMPLES),
            planModuleErasure(AndroidCollectionSource.BATTERY),
        )
    }

    // Declining a per-sensor module clears only that sensor's tagged rows.
    @Test
    fun discardSensorModuleClearsOnlyItsSensorSamples() {
        assertEquals(
            ModuleErasure.ClearSensor("accelerometer"),
            planModuleErasure(AndroidCollectionSource.SENSOR_ACCELEROMETER),
        )
        assertEquals(
            ModuleErasure.ClearSensor("light"),
            planModuleErasure(AndroidCollectionSource.SENSOR_LIGHT),
        )
    }

    // Declining user_identification clears its dedicated userQueue.
    @Test
    fun discardUserIdentificationClearsUserQueue() {
        assertEquals(
            ModuleErasure.ClearDedicated(ModuleQueue.USER_QUEUE),
            planModuleErasure(AndroidCollectionSource.USER_IDENTIFICATION),
        )
    }

    // Only App Usage rows are queued in dataQueue since the separation; every other usage-log type has its own table.
    @Test
    fun appUsageKeepsTheSharedQueueAndTheSeparatedTypesClearTheirOwn() {
        assertEquals(
            ModuleErasure.ClearDedicated(ModuleQueue.SHARED_DATA_QUEUE),
            planModuleErasure(AndroidCollectionSource.USAGE_EVENTS),
        )
        assertEquals(
            ModuleErasure.ClearDedicated(ModuleQueue.SYSTEM_EVENT_SAMPLES),
            planModuleErasure(AndroidCollectionSource.DEVICE_LIFECYCLE),
        )
        assertEquals(
            ModuleErasure.ClearDedicated(ModuleQueue.IN_APP_SECTION_SAMPLES),
            planModuleErasure(AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS),
        )
        assertEquals(
            ModuleErasure.ClearDedicated(ModuleQueue.NOTIFICATION_SAMPLES),
            planModuleErasure(AndroidCollectionSource.NOTIFICATIONS),
        )
    }

    @Test
    fun everyDedicatedExpansionModuleClearsItsOwnQueue() {
        val expected = mapOf(
            AndroidCollectionSource.ACCESSIBILITY_INTERACTION to ModuleQueue.INTERACTION_SAMPLES,
            AndroidCollectionSource.AUDIO_ACTIVITY to ModuleQueue.AUDIO_ACTIVITY_SAMPLES,
            AndroidCollectionSource.AUDIO_CONTENT to ModuleQueue.AUDIO_CONTENT_SAMPLES,
            AndroidCollectionSource.NOTIFICATION_ACTIVITY to ModuleQueue.NOTIFICATION_ACTIVITY_SAMPLES,
            AndroidCollectionSource.SLEEP_SEGMENTS to ModuleQueue.SLEEP_SAMPLES,
            AndroidCollectionSource.ACTIVITY_RECOGNITION to ModuleQueue.ACTIVITY_RECOGNITION_SAMPLES,
            AndroidCollectionSource.HEALTH_CONNECT to ModuleQueue.HEALTH_METRIC_SAMPLES,
            AndroidCollectionSource.CONNECTIVITY to ModuleQueue.CONNECTIVITY_STATE_SAMPLES,
            AndroidCollectionSource.APP_NETWORK_USAGE to ModuleQueue.APP_NETWORK_USAGE_SAMPLES,
            AndroidCollectionSource.DEVICE_SETTINGS to ModuleQueue.DEVICE_SETTINGS_SAMPLES,
        )
        expected.forEach { (module, queue) ->
            assertEquals(
                "erasure for ${module.id}",
                ModuleErasure.ClearDedicated(queue),
                planModuleErasure(module),
            )
        }
    }

    @Test
    fun restrictedQueuesUseSchemaLevelCleanupWithoutRoomDaoAccess() {
        val expected = mapOf(
            ModuleQueue.INTERACTION_SAMPLES to "interaction_samples",
            ModuleQueue.AUDIO_ACTIVITY_SAMPLES to "audio_activity_samples",
            ModuleQueue.AUDIO_CONTENT_SAMPLES to "audio_content_samples",
            ModuleQueue.NOTIFICATION_ACTIVITY_SAMPLES to "notification_activity_samples",
            ModuleQueue.SLEEP_SAMPLES to "sleep_samples",
            ModuleQueue.ACTIVITY_RECOGNITION_SAMPLES to "activity_recognition_samples",
            ModuleQueue.HEALTH_METRIC_SAMPLES to "health_metric_samples",
        )
        expected.forEach { (queue, table) ->
            assertEquals(table, restrictedQueueTable(queue))
        }
    }

    // Declining a module with no dedicated queue is a no-op clear.
    @Test
    fun discardOnModuleWithoutDedicatedQueueIsNoop() {
        assertEquals(
            ModuleErasure.NoDedicatedQueue,
            planModuleErasure(AndroidCollectionSource.UPLOAD_DIAGNOSTICS),
        )
    }
}
