package com.openlattice.chronicle.collection.sensors

import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.collection.sink.FakeSensorSampleDao
import com.openlattice.chronicle.collection.sink.SensorSampleSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Without activity recognition the step counter failed to register three times and was then dropped with a log line. It
 * now waits for the grant without retrying, and the app is told so that the study and the dashboard see missing access.
 */
class SensorAccessMissingTest {
    private val activityRecognition = "android.permission.ACTIVITY_RECOGNITION"
    private val gateway = FakeSensorGateway().apply { missing[AndroidSensorType.stepCounter] = setOf(activityRecognition) }
    private val scheduler = ManualSensorRuntimeScheduler()
    private val reports get() = gateway.accessReports
    private val runtime = SensorRuntimeController(gateway, FakeSensorRuntimeSettings(sensors = setOf(AndroidSensorType.stepCounter)),
        SensorSampleSink(FakeSensorSampleDao()), scheduler)

    @Test fun aSensorWithoutItsAndroidAccessIsReportedAndNotRetried() {
        runtime.start()

        assertEquals(listOf(AndroidSensorType.stepCounter to setOf(activityRecognition)), reports)
        assertTrue("Android is not asked to register it", gateway.persistentRegistrationAttempts.isEmpty())
        assertTrue("no retry is scheduled", scheduler.scheduled.isEmpty())
    }

    @Test fun theGrantArmsItAtTheNextReconcile() {
        runtime.start()
        gateway.missing.clear()

        runtime.reconcile()

        assertEquals(listOf(AndroidSensorType.stepCounter), gateway.registeredPersistent)
        assertEquals(1, reports.size)
    }
}
