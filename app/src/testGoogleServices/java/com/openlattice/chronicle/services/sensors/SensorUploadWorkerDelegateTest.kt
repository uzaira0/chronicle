package com.openlattice.chronicle.services.sensors

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.api.RestrictedChronicleStudyApi
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.ParticipantDecision
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.services.upload.ServerRelease
import com.openlattice.chronicle.services.upload.decodedUploadBody
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.CollectionModuleStateEntity
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UPLOAD_EVIDENCE_CALLBACK
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.util.UUID
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SensorUploadWorkerDelegateTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: ChronicleDb
    private lateinit var server: UploadServerEntity
    private val posts = mutableListOf<List<AndroidSensorSample>>()

    @Before fun setUp() {
        val prefs = context.getSharedPreferences("sensor-uploader-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        EnrollmentTestStores.prefs = prefs
        db = Room.inMemoryDatabaseBuilder(context, ChronicleDb::class.java).allowMainThreadQueries().addCallback(UPLOAD_EVIDENCE_CALLBACK).build()
        EnrollmentTestStores.db = db
        val id = db.uploadServerDao().insert(UploadServerEntity(name = "study", url = "https://localhost",
            studyId = "11111111-1111-1111-1111-111111111111", participantId = "p1", sourceRandomDeviceId = "d1"))
        server = db.uploadServerDao().getById(id)!!
    }

    @After fun tearDown() {
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
        db.close()
    }

    private fun sample(id: String, type: String = "accelerometer") = SensorSampleEntry(UUID.nameUUIDFromBytes(id.toByteArray()).toString(),
        type, "2026-10-01T00:00:00Z", "UTC", 1f, 2f, 3f, null, 3)

    private fun ids(samples: List<AndroidSensorSample>) = samples.mapTo(linkedSetOf()) { it.id }

    private fun uploader(respond: (List<AndroidSensorSample>) -> UploadReceipt = {
        UploadReceipt(ids(it), emptySet(), 1)
    }): SensorUploadWorkerDelegate {
        val api = Proxy.newProxyInstance(RestrictedChronicleStudyApi::class.java.classLoader,
            arrayOf(RestrictedChronicleStudyApi::class.java)) { _, method, args ->
            check(method.name == "uploadAndroidSensorDataReceipt")
            val samples = decodedUploadBody<List<AndroidSensorSample>>(args!![3])
            posts += samples
            respond(samples)
        } as RestrictedChronicleStudyApi
        return SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api })
    }

    private fun httpError(status: Int, body: String = "refused"): Nothing =
        throw retrofit2.HttpException(retrofit2.Response.error<Any>(status, body.toResponseBody()))

    @Test fun backlogDrainsPastTheFirstBatchInOneRun() {
        db.sensorSampleDao().insertAll((0..SENSOR_UPLOAD_BATCH_SIZE).map { sample("row-$it") })
        assertEquals(0, uploader().execute())
        assertEquals(listOf(SENSOR_UPLOAD_BATCH_SIZE, 1), posts.map { it.size })
        assertEquals(0, db.sensorSampleDao().count())
    }

    @Test fun aStudyDisabledSensorsQueuedRowsStillUploadForTheServerToDecide() {
        val disabled = sample("disabled", "gyroscope")
        val active = sample("active")
        db.sensorSampleDao().insertAll(listOf(disabled, active))
        db.collectionModuleStateDao().upsertAll(listOf(CollectionModuleStateEntity(
            AndroidCollectionSource.SENSOR_GYROSCOPE.id, false, ParticipantDecision.ACCEPTED.name,
            0, false, 2)))

        assertEquals(0, uploader().execute())

        assertEquals(setOf(disabled.id, active.id), posts.flatten().mapTo(mutableSetOf()) { it.id.toString() })
        assertEquals(0, db.sensorSampleDao().count())
    }

    @Test fun credentialRefusalRetainsTheRowsAndTheNextRunRetries() {
        db.sensorSampleDao().insertAll(listOf(sample("active")))
        val delegate = uploader { httpError(HttpURLConnection.HTTP_UNAUTHORIZED) }
        assertEquals(1, delegate.execute())
        assertEquals(1, delegate.execute())
        assertEquals(2, posts.size)
        assertEquals(1, db.sensorSampleDao().count())
    }

    @Test fun mixedReceiptDeletesStoredAndDiscardedRowsWithoutResending() {
        val rows = listOf(sample("accepted"), sample("discarded", "gyroscope"))
        db.sensorSampleDao().insertAll(rows)
        val delegate = uploader { samples ->
            fun of(type: AndroidSensorType) = ids(samples.filter { it.sensor == type })
            UploadReceipt(of(AndroidSensorType.accelerometer), of(AndroidSensorType.gyroscope), 2)
        }
        assertEquals(0, delegate.execute())
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(0, delegate.execute())
        assertEquals(1, posts.size)
    }

    @Test fun incompleteReceiptCannotDeleteAnySubmittedRow() {
        val rows = listOf(sample("accepted"), sample("unknown", "gyroscope"))
        db.sensorSampleDao().insertAll(rows)
        assertEquals(1, uploader { samples -> UploadReceipt(setOf(samples.first().id), emptySet(), 1) }.execute())
        assertEquals(rows.sortedBy { it.id }, db.sensorSampleDao().getOldest(SENSOR_UPLOAD_BATCH_SIZE))
    }

    @Test fun acceptedBatchAndCountersCommitTogetherAcrossRetry() {
        db.sensorSampleDao().insertAll(listOf(sample("only")))
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_stats BEFORE INSERT ON upload_stats BEGIN SELECT RAISE(ABORT, 'stats down'); END",
        )

        assertThrows(SQLiteConstraintException::class.java) { uploader().execute() }

        assertEquals("an incomplete acknowledgment keeps the row", 1, db.sensorSampleDao().count())
        assertEquals(0, db.uploadServerDao().getById(server.id)!!.sensorUploadSuccessCount)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_stats")
        assertEquals(0, uploader().execute())
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(1, db.uploadServerDao().getById(server.id)!!.sensorUploadSuccessCount)
        assertEquals(1, db.uploadStatsDao().getRecentStats(server.id, 1).single().sensorSamplesUploaded)
        assertEquals("the retry carries the same sample identity", ids(posts[0]), ids(posts[1]))
    }

    /** The server's 400 for rows it cannot confirm, in the sensor-rejection contract of 2026-12-02. */
    private fun refusal(rows: List<Pair<UUID, String>>): Nothing = httpError(HttpURLConnection.HTTP_BAD_REQUEST,
        """{"status":400,"code":"${UploadLimits.UPLOAD_ROW_REJECTED_CODE}","message":"refused","rejectedRows":[""" +
            rows.joinToString(",") { (id, reason) ->
                val (code, field) = reason.split(':').let { it[0] to it.getOrNull(1) }
                """{"id":"$id","reason":"$code"""" + (field?.let { ""","field":"$it"""" } ?: "") + "}"
            } + "]}")

    private fun quarantined() = db.localDataQuarantineDao().forSource(UploadQueueTable.SENSOR.tableName)
        .associate { it.sourceId.substringAfterLast(':') to it.reason }

    private fun newRelease(release: String) = ServerRelease.resendRefusedRows(context, db,
        ResearchErasureFence(context).queuedCaptureWindows(), db.uploadServerDao().getById(server.id)!!, release)

    @Test fun theReleaseCheckpointDoesNotStoreAnEnrollmentIdentifierInPlaintext() {
        newRelease("2026.12.3")
        assertTrue(context.getSharedPreferences("chronicle_server_release", Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test fun migratingTheReleaseCheckpointDoesNotResendUnderTheSameRelease() {
        val legacy = context.getSharedPreferences("chronicle_server_release", Context.MODE_PRIVATE)
        assertTrue(legacy.edit().putString("${server.id}:${server.createdAt}", "2026.12.3").commit())
        val rejected = sample("pending-release-migration")
        db.sensorSampleDao().insertAll(listOf(rejected))
        assertEquals(0, uploader { refusal(listOf(UUID.fromString(rejected.id) to "CONTENT_DIFFERS:values")) }.execute())

        newRelease("2026.12.3")
        assertEquals(setOf(rejected.id), quarantined().keys)
        assertTrue(context.getSharedPreferences("chronicle_server_release", Context.MODE_PRIVATE).all.isEmpty())

        newRelease("2026.12.4")
        assertEquals(listOf(rejected), db.sensorSampleDao().getOldest(10))
    }

    /** Before, one bad row halved its batch until it stood alone: nineteen requests for a batch of 500. */
    @Test fun aRefusalNamingRowsQuarantinesExactlyThoseWithTheServersReasonAndSendsTheRestOnce() {
        val rows = (0 until 6).map { sample("row-$it") }
        db.sensorSampleDao().insertAll(rows)
        val reused = UUID.fromString(rows[1].id)
        val foreign = UUID.fromString(rows[4].id)
        val delegate = uploader { samples ->
            if (samples.any { it.id == reused }) refusal(listOf(reused to "CONTENT_DIFFERS:values", foreign to "ID_STORED_ELSEWHERE"))
            UploadReceipt(ids(samples), emptySet(), 1)
        }

        assertEquals(0, delegate.execute())

        assertEquals(listOf(6, 4), posts.map { it.size })
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(mapOf(rows[1].id to "UPLOAD_REJECTED:CONTENT_DIFFERS:values", rows[4].id to "UPLOAD_REJECTED:ID_STORED_ELSEWHERE"),
            quarantined())
    }

    @Test fun aRefusalThatNamesNoRowStillSplitsTheBatch() {
        db.sensorSampleDao().insertAll((0 until 4).map { sample("row-$it") })
        val bad = UUID.fromString(sample("row-2").id)
        val delegate = uploader { samples ->
            if (samples.any { it.id == bad }) httpError(HttpURLConnection.HTTP_BAD_REQUEST,
                """{"code":"${UploadLimits.UPLOAD_ROW_REJECTED_CODE}","message":"refused"}""")
            UploadReceipt(ids(samples), emptySet(), 1)
        }
        assertEquals(0, delegate.execute())
        assertEquals(mapOf(bad.toString() to "UPLOAD_REJECTED"), quarantined())
    }

    @Test fun negativeZeroRefusedWithoutARowListIsDeliveredAfterTheServerUpgrade() {
        val reading = sample("before-receipt-fix").copy(x = -0f, y = 9.81f, z = -0f, valuesJson = "[-0.0, 9.81, -0.0]")
        val dao = db.sensorSampleDao()
        newRelease("2026.12.3")
        dao.insertAll(listOf(reading))
        val oldServer = uploader {
            httpError(400, """{"code":"${UploadLimits.UPLOAD_ROW_REJECTED_CODE}","message":"refused"}""")
        }
        assertEquals(0, oldServer.execute())
        assertEquals(mapOf(reading.id to "UPLOAD_REJECTED"), quarantined())
        newRelease("2026.12.3")
        assertEquals(0, dao.count())

        newRelease("2026.12.4")
        assertEquals(0, uploader().execute())
        assertEquals(0, uploader().execute())
        assertEquals(listOf(reading.toAndroidSensorSample(), reading.toAndroidSensorSample()), posts.flatten())
        assertEquals(0, dao.count())
        assertEquals(emptyMap<String, String>(), quarantined())
        assertEquals(1, db.uploadServerDao().getById(server.id)!!.sensorUploadSuccessCount)
    }

    /**
     * A server bug refused rows carrying -0.0 in `values` (its re-read compare) and the app stranded them. A refused row now goes
     * back to its queue once for each new server release, with its own id and the values it was captured with.
     */
    @Test fun refusedRowsAreSentOnceMoreForEachNewServerReleaseWithTheirIdAndExactValues() {
        val gyro = sample("gyro", "gyroscope").copy(x = -0f, y = 1.5f, z = -0f, valuesJson = "[-0.0, 1.5, -0.0]")
        val erased = sample("erased")
        db.sensorSampleDao().insertAll(listOf(gyro, erased))
        var refuse = true
        val delegate = uploader { samples ->
            if (refuse) refusal(samples.map { it.id to if (it.id.toString() == gyro.id) "ID_STORED_ELSEWHERE"
                else "BEFORE_ERASURE_CUTOFF" })
            UploadReceipt(ids(samples), emptySet(), 1)
        }
        assertEquals(0, delegate.execute())
        assertEquals(setOf(gyro.id, erased.id), quarantined().keys)

        newRelease("2026.12.3")
        assertEquals("a row before the erasure cutoff stays aside", listOf(erased.id), quarantined().keys.toList())
        assertEquals(listOf(gyro.id), db.sensorSampleDao().getOldest(10).map { it.id })
        assertEquals(0, delegate.execute())
        assertEquals("refused again under the same release", setOf(gyro.id, erased.id), quarantined().keys)

        newRelease("2026.12.3")
        assertEquals("once per release", 0, db.sensorSampleDao().count())

        newRelease("2026.12.4")
        refuse = false
        posts.clear()
        assertEquals(0, delegate.execute())
        val sent = posts.single().single()
        assertEquals(gyro.id, sent.id.toString())
        assertEquals((-0f).toRawBits(), sent.x!!.toRawBits())
        assertEquals((-0f).toRawBits(), sent.z!!.toRawBits())
        assertEquals(listOf(-0f, 1.5f, -0f).map { it.toRawBits() }, sent.values.map { it.toRawBits() })
        assertEquals(listOf(erased.id), quarantined().keys.toList())
    }

    /** SQLite keeps a REAL -0.0 as integer 0; the values text keeps the reading, and the upload sends it exactly. */
    @Test fun negativeZeroIsUploadedAsCaptured() {
        db.sensorSampleDao().insertAll(listOf(sample("zero").copy(x = -0f, y = 0f, z = -0f, valuesJson = "[-0.0, 0.0, -0.0]")))
        val stored = db.sensorSampleDao().getOldest(1).single()
        assertEquals("the column loses the sign", 0f.toRawBits(), stored.x!!.toRawBits())
        val wire = stored.toAndroidSensorSample()
        assertEquals((-0f).toRawBits(), wire.x!!.toRawBits())
        assertEquals(0f.toRawBits(), wire.y!!.toRawBits())
        assertEquals((-0f).toRawBits(), wire.z!!.toRawBits())
    }

    @Test fun malformedSampleMovesToQuarantineWithoutBlockingItsSibling() {
        val malformed = sample("malformed").copy(timestamp = "not-a-timestamp")
        val valid = sample("valid")
        db.sensorSampleDao().insertAll(listOf(malformed, valid))

        assertEquals(0, uploader().execute())

        assertEquals(listOf(listOf(valid.toAndroidSensorSample())), posts)
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(1, db.localDataQuarantineDao().count(UploadQueueTable.SENSOR.tableName))
        val diagnostic = db.uploadDiagnosticDao().forEnrollment(server.studyId, server.participantId,
            server.sourceRandomDeviceId, "${server.id}:${server.createdAt}").single()
        assertEquals(LocalUploadModuleFamily.SENSOR.name, diagnostic.moduleFamily)
        assertEquals(LocalOperationalIssue.SAMPLE_QUARANTINED.name, diagnostic.issueCode)
    }
}
