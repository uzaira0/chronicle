package com.openlattice.chronicle.services.sensors

import com.openlattice.chronicle.services.upload.recordDecisionDelivery
import com.openlattice.chronicle.storage.QUEUE_CAPTURE_VERSION_KEY
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.nextDecisionSeq
import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.api.RestrictedChronicleStudyApi
import com.openlattice.chronicle.collection.sensors.FakeSensorGateway
import com.openlattice.chronicle.collection.sensors.FakeSensorRuntimeSettings
import com.openlattice.chronicle.collection.sensors.ManualSensorRuntimeScheduler
import com.openlattice.chronicle.collection.sensors.SensorRuntimeController
import com.openlattice.chronicle.collection.sink.SensorSampleSink
import com.openlattice.chronicle.services.upload.decodedUploadBody
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UPLOAD_EVIDENCE_CALLBACK
import com.openlattice.chronicle.storage.UploadServerEntity
import java.lang.reflect.Proxy
import java.time.OffsetDateTime
import java.time.ZoneId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A sensor too slow to fill a flush batch still reaches the server on the upload schedule, not only in RAM. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class LowRateSensorFlushTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: ChronicleDb

    @Before fun setUp() {
        EnrollmentTestStores.prefs = context.getSharedPreferences("low-rate-sensor-test", Context.MODE_PRIVATE)
            .also { it.edit().clear().commit() }
        db = Room.inMemoryDatabaseBuilder(context, ChronicleDb::class.java).allowMainThreadQueries()
            .addCallback(UPLOAD_EVIDENCE_CALLBACK).build()
        EnrollmentTestStores.db = db
        db.nextDecisionSeq()
        db.lifecycleStateDao().upsert(LifecycleStateEntity(QUEUE_CAPTURE_VERSION_KEY, "1", 0))
        db.uploadServerDao().insert(UploadServerEntity(name = "study", url = "https://localhost",
            studyId = "11111111-1111-1111-1111-111111111111", participantId = "p1", sourceRandomDeviceId = "d1"))
        db.recordDecisionDelivery(checkNotNull(db.uploadServerDao().getConfiguredServer()), 1, 1)
    }

    @After fun tearDown() {
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
        db.close()
    }

    @Test fun aBufferedLowRateSampleIsUploadedByTheNextSensorUploadRun() {
        val runtime = SensorRuntimeController(FakeSensorGateway(), FakeSensorRuntimeSettings(),
            SensorSampleSink(db.sensorSampleDao()), ManualSensorRuntimeScheduler(executeImmediately = false))
        runtime.recordSample(AndroidSensorType.proximity, floatArrayOf(5f), 3)
        assertEquals(1, runtime.bufferedCount)
        val posts = upload(runtime)
        assertEquals(listOf(1), posts.map { it.size })
    }

    @Test fun aLightOnlyQueuePreservesSamplesAcrossForwardAndBackwardClockSteps() {
        val light = AndroidSensorType.light
        val scheduler = ManualSensorRuntimeScheduler(executeImmediately = false)
        val runtime = SensorRuntimeController(FakeSensorGateway(), FakeSensorRuntimeSettings(sensors = setOf(light)),
            SensorSampleSink(db.sensorSampleDao()), scheduler)
        val captureZone = ZoneId.systemDefault()
        val start = OffsetDateTime.parse("2026-12-06T02:00:00Z")
        val captures = listOf(start, start.plusHours(2), start.minusHours(2))
        runtime.start()
        scheduler.runNextExecution()
        captures.forEach {
            runtime.recordSample(light, floatArrayOf(18f), 3, it)
            scheduler.runNextExecution()
        }

        assertEquals(captures.size, db.sensorSampleDao().count())
        val posted = upload(runtime).flatten()
        assertEquals(captures.map { it.toInstant() }.sorted(), posted.map { it.timestamp.toInstant() }.sorted())
        assertEquals(captures.map { OffsetDateTime.ofInstant(it.toInstant(), captureZone) }.sorted(),
            posted.map { it.timestamp }.sorted())
        assertEquals(List(captures.size) { captureZone.id }, posted.map { it.timezone })
        assertEquals(captures.size, posted.map { it.id }.distinct().size)
        assertEquals(0, db.sensorSampleDao().count())
    }

    @Test fun tabletRatesFitInTheRuntimeBufferBetweenSuccessfulUploads() {
        val scheduler = ManualSensorRuntimeScheduler(executeImmediately = false)
        val runtime = SensorRuntimeController(FakeSensorGateway(), FakeSensorRuntimeSettings(),
            SensorSampleSink(db.sensorSampleDao()), scheduler)
        val motion = listOf(AndroidSensorType.accelerometer, AndroidSensorType.gyroscope, AndroidSensorType.magnetometer,
            AndroidSensorType.gravity, AndroidSensorType.linearAcceleration, AndroidSensorType.rotationVector)
        val at = OffsetDateTime.parse("2026-12-06T02:00:00-06:00")
        var peak = 0
        repeat(15 * 60 * 10) { tick ->
            val timestamp = at.plusNanos(tick * 100_000_000L)
            // Feed every light callback, a higher storage load than the real on-change gateway admits.
            runtime.recordSample(AndroidSensorType.light, floatArrayOf(18f), 3, timestamp)
            if (tick % 3_000 < 300 && tick % 2 == 0) {
                motion.forEach { runtime.recordSample(it, floatArrayOf(1f, 2f, 3f), 3, timestamp) }
            }
            peak = maxOf(peak, runtime.bufferedCount)
            scheduler.runNextExecution()
        }
        val samples = upload(runtime).flatten()
        assertEquals(9_000, samples.count { it.sensor == AndroidSensorType.light })
        motion.forEach { sensor -> assertEquals(450, samples.count { it.sensor == sensor }) }
        assertEquals(samples.size, samples.map { it.id }.distinct().size)
        assertEquals(0L, runtime.droppedCount)
        assertEquals(0, db.sensorSampleDao().count())
        check(peak < SensorRuntimeController.MAX_BUFFERED_SAMPLES)
    }

    private fun upload(runtime: SensorRuntimeController): List<List<AndroidSensorSample>> {
        val posts = mutableListOf<List<AndroidSensorSample>>()
        val api = Proxy.newProxyInstance(RestrictedChronicleStudyApi::class.java.classLoader,
            arrayOf(RestrictedChronicleStudyApi::class.java)) { _, _, args ->
            val samples = decodedUploadBody<List<AndroidSensorSample>>(args!![3])
            posts += samples
            UploadReceipt(samples.mapTo(linkedSetOf()) { it.id }, emptySet(), 1)
        } as RestrictedChronicleStudyApi

        assertEquals(0, SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute())

        assertEquals(0, runtime.bufferedCount)
        runtime.stop()
        return posts
    }
}
