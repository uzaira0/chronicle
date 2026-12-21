package com.openlattice.chronicle.services.sensors

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.api.RestrictedChronicleStudyApi
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.QueueCaptureWindows
import com.openlattice.chronicle.services.upload.ServerRelease
import com.openlattice.chronicle.services.upload.BackupHolds
import com.openlattice.chronicle.services.upload.BackupRow
import com.openlattice.chronicle.services.upload.BackupResponse
import com.openlattice.chronicle.services.upload.recordDecisionDelivery
import com.openlattice.chronicle.services.upload.uploadedBodyBytes
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UPLOAD_EVIDENCE_CALLBACK
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.serializeMalformedRow
import com.openlattice.chronicle.storage.sensorUploadPage
import com.openlattice.chronicle.storage.UploadQueueEvidence
import java.lang.reflect.Proxy
import java.time.OffsetDateTime
import java.util.UUID
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SensorBurst413Test {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db = Room.inMemoryDatabaseBuilder(context, ChronicleDb::class.java)
        .allowMainThreadQueries().addCallback(UPLOAD_EVIDENCE_CALLBACK).build()
    private val start = OffsetDateTime.parse("2026-10-01T00:00:00Z")
    private val sent = mutableListOf<ByteArray>()

    @After fun close() {
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
        db.close()
    }

    private fun refuse() {
        val api = Proxy.newProxyInstance(RestrictedChronicleStudyApi::class.java.classLoader,
            arrayOf(RestrictedChronicleStudyApi::class.java)) { _, method, args ->
            check(method.name == "uploadSensorBursts")
            sent += uploadedBodyBytes(args!![3])
            val error = """{"status":413,"type":"tag:chronicle.internal,2026:REQUEST_TOO_LARGE"}"""
            throw HttpException(Response.error<Any>(413, error.toResponseBody()))
        } as RestrictedChronicleStudyApi
        assertEquals(0, SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute())
    }

    private fun replay(size: Int) {
        EnrollmentTestStores.prefs = context.getSharedPreferences("sensor-413", Context.MODE_PRIVATE)
        EnrollmentTestStores.db = db
        val id = db.uploadServerDao().insert(UploadServerEntity(name = "study", url = "https://localhost",
            studyId = UUID.randomUUID().toString(), participantId = "p", sourceRandomDeviceId = "d"))
        val server = checkNotNull(db.uploadServerDao().getById(id))
        db.recordDecisionDelivery(server, 3, 4)
        release(version = "A")
        val rows = List(size) { i -> SensorSampleEntry(UUID.randomUUID().toString(), "accelerometer",
            start.plusNanos(i * 1_000_000L).toString(), "UTC", 1f, 2f, 3f, null, 3) }
        db.runInTransaction {
            rows.forEach { db.openHelper.writableDatabase.execSQL(
                "INSERT INTO capture_order(queueKey) VALUES(?)", arrayOf("SENSOR:${it.id}")) }
            SensorBursts(db).encode(rows.map { it.toAndroidSensorSample(true) })
            val accepted = BackupResponse("12:3", "00000000/000000FF", null, false, protobuf = true)
            val holds = BackupHolds(db, server)
            holds.observe(accepted, true)
            rows.forEach {
                val key = "SENSOR:${it.id}"
                holds.save(BackupRow(key, key, 0, listOf(AndroidCollectionSource.SENSOR_ACCELEROMETER)), it.timestamp,
                    serializeMalformedRow(it), 3, 4, accepted)
            }
            holds.observe(accepted.copy(lineage = "12:4", accepted = null), false)
            holds.settle()
        }
        refuse()
        assertEquals(1, sent.size)
        assertEquals(size, db.localDataQuarantineDao().forSource("sensor_samples").size)
    }

    private fun release(windows: List<LongRange> = emptyList(), version: String = "B") =
        ServerRelease.resendRefusedRows(context, db, QueueCaptureWindows(windows, Long.MIN_VALUE, 0, emptyList()),
            checkNotNull(db.uploadServerDao().getConfiguredServer()), version)

    @Test fun retryIncludesEveryMemberAcrossBothArchiveAndUploadPages() {
        replay(501)
        release()
        assertEquals(501, db.sensorSampleDao().count())
        refuse()
        assertEquals(2, sent.size)
        assertArrayEquals(sent.first(), sent.last())
    }

    @Test fun pauseOverOneMemberKeepsTheWholeBurstArchived() {
        replay(2)
        val paused = start.toInstant().toEpochMilli() + 1
        release(listOf(paused..paused))
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(2, db.localDataQuarantineDao().forSource("sensor_samples").size)
        release()
        assertEquals(2, db.sensorSampleDao().count())
        refuse()
        release()
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(2, sent.size)
        assertArrayEquals(sent.first(), sent.last())
    }

    @Test fun refusalWithoutOriginalAuthorizationStaysArchived() {
        replay(1)
        db.openHelper.writableDatabase.execSQL("DELETE FROM upload_queue_evidence WHERE payloadType='QUARANTINE'")
        release()
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(1, db.localDataQuarantineDao().forSource("sensor_samples").size)
    }

    @Test fun missingGroupEvidenceKeepsEveryMemberArchived() {
        replay(2)
        db.openHelper.writableDatabase.execSQL(
            "DELETE FROM lifecycle_state WHERE key=(SELECT min(key) FROM lifecycle_state WHERE key GLOB 'size:row:*')",
        )
        release()
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(2, db.localDataQuarantineDao().forSource("sensor_samples").size)
    }

    @Test fun inconsistentDecisionKeepsEveryMemberArchived() {
        replay(2)
        db.openHelper.writableDatabase.execSQL("""UPDATE upload_queue_evidence SET decisionSeq=8
            WHERE rowId=(SELECT min(id) FROM local_data_quarantine)""")
        release()
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(2, db.localDataQuarantineDao().forSource("sensor_samples").size)
    }

    @Test fun existingLiveIdKeepsTheOriginalBurstArchived() {
        replay(2)
        val id = db.localDataQuarantineDao().forSource("sensor_samples").first().sourceId.substringAfterLast(':')
        val collision = SensorSampleEntry(id, "light", start.toString(), "UTC", 9f, null, null, null, 3)
        db.sensorSampleDao().insertAll(listOf(collision))
        release()
        assertEquals(listOf(collision), db.sensorSampleDao().getOldest(5))
        assertEquals(2, db.localDataQuarantineDao().forSource("sensor_samples").size)
    }

    @Test fun laterCapturePassesAnIncompleteBurstAfterErasure() {
        replay(3)
        release()
        val dao = db.sensorSampleDao()
        dao.deleteByIds(listOf(dao.getOldest(1).single().id))
        val later = SensorSampleEntry(UUID.randomUUID().toString(), "accelerometer", start.plusMinutes(1).toString(),
            "UTC", 1f, 2f, 3f, null, 3)
        dao.insertAll(listOf(later))
        db.uploadQueueEvidenceDao().put(listOf(UploadQueueEvidence("SENSOR", later.id, 3, 4)))
        assertEquals(listOf(later), db.sensorUploadPage(2, emptyList()))
        assertEquals(3, dao.count())
    }
}
