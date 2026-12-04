package com.openlattice.chronicle.collection.sensors

import android.app.Application
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.collection.state.CollectionPersistenceGuard
import com.openlattice.chronicle.generated.CollectionDefaultValues
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.SensorBuilder

/** The production gateway stores light, proximity and orientation on change; step counts keep every event. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class OnChangeStorageGatewayTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val captured = mutableListOf<Pair<Float, Long>>()
    private val second = TimeUnit.SECONDS.toNanos(1)

    private val gateway = AndroidSensorGateway(context, object : SensorGateway.SampleListener {
        override fun onSample(sensorType: AndroidSensorType, values: FloatArray, accuracy: Int, timestamp: OffsetDateTime) = Unit
        override fun onTrigger(sensorType: AndroidSensorType, values: FloatArray, timestamp: OffsetDateTime) = Unit
        override fun onCapturedSample(sensorType: AndroidSensorType, values: FloatArray, accuracy: Int?,
                                      timestamp: OffsetDateTime, origin: CollectionPersistenceGuard, elapsedNanos: Long) {
            captured += values[0] to elapsedNanos
        }
    })

    @After fun unregister() = gateway.unregisterAll()

    private fun deliver(type: Int, value: Float, eventNanos: Long) = shadowOf(manager).sendSensorEventToListeners(
        SensorEventBuilder.newBuilder(manager.getDefaultSensor(type), floatArrayOf(value)).setTimestamp(eventNanos).build())

    @Test fun lightAtTenHertzWithRepeatsIsStoredOnChangeAtOneHertzAndItsLastValueIsKept() {
        shadowOf(manager).addSensor(SensorBuilder.newBuilder().setType(Sensor.TYPE_LIGHT).build())
        val start = SystemClock.elapsedRealtimeNanos()
        assertTrue(gateway.registerPersistentSensor(AndroidSensorType.light, CollectionDefaultValues.SENSOR_RATE_HZ))
        // Ten seconds at 10 Hz; the reading changes every half second, faster than the 1 Hz cap.
        for (i in 0 until 100) deliver(Sensor.TYPE_LIGHT, (i / 5).toFloat(), start + i * second / 10)
        // One reading per one-second slot; a change held for its slot keeps the time it was read.
        assertTrue("stored ${captured.size} of 100", captured.size in 10..11)
        assertTrue("each stored reading is a change", captured.zipWithNext { a, b -> b.first > a.first }.all { it })

        // The room settles at 19 lx between slots: the held reading is stored when its slot opens, with its own time.
        // (The events above are stamped up to ten seconds ahead of Robolectric's paused clock.)
        shadowOf(Looper.getMainLooper()).idleFor(12, TimeUnit.SECONDS)
        assertEquals(19f to start + 99 * second / 10, captured.last())
    }

    @Test fun aStudyRateRaisesTheLightCap() {
        shadowOf(manager).addSensor(SensorBuilder.newBuilder().setType(Sensor.TYPE_LIGHT).build())
        val start = SystemClock.elapsedRealtimeNanos()
        assertTrue(gateway.registerPersistentSensor(AndroidSensorType.light, 10))
        for (i in 0 until 100) deliver(Sensor.TYPE_LIGHT, i.toFloat(), start + i * second / 10)
        assertEquals(100, captured.size)
    }

    @Test fun everyStepCounterEventIsKept() {
        shadowOf(manager).addSensor(SensorBuilder.newBuilder().setType(Sensor.TYPE_STEP_COUNTER).build())
        val start = SystemClock.elapsedRealtimeNanos()
        assertTrue(gateway.registerPersistentSensor(AndroidSensorType.stepCounter, CollectionDefaultValues.SENSOR_RATE_HZ))
        for (i in 0 until 20) deliver(Sensor.TYPE_STEP_COUNTER, 54f + i, start + i * second / 20)
        assertEquals(20, captured.size)
    }
}
