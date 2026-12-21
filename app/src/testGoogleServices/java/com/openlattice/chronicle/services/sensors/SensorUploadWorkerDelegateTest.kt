package com.openlattice.chronicle.services.sensors

import com.openlattice.chronicle.services.upload.recordDecisionDelivery
import com.openlattice.chronicle.storage.QUEUE_CAPTURE_VERSION_KEY
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.nextDecisionSeq
import android.app.Application
import com.openlattice.chronicle.services.upload.CollectedUploadBody
import com.openlattice.chronicle.services.upload.BackupHolds
import com.openlattice.chronicle.services.upload.BackupRow
import com.openlattice.chronicle.services.upload.BackupResponse
import com.openlattice.chronicle.services.upload.uploadedBodyBytes
import com.openlattice.chronicle.sensor.SensorUpload
import com.openlattice.chronicle.serialization.ChronicleCallAdapterFactory
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.serializeMalformedRow
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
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
import com.openlattice.chronicle.collection.CollectionUploadEvidence
import com.openlattice.chronicle.collection.state.ParticipantDecision
import com.openlattice.chronicle.collection.state.QueueCaptureWindows
import com.openlattice.chronicle.collection.state.dropQueuedCapturesInside
import com.openlattice.chronicle.collection.state.releaseClockHolds
import com.openlattice.chronicle.time.HistoricalClockFrame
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
import java.time.OffsetDateTime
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
internal abstract class SensorUploadFixture {
    protected val context: Context = ApplicationProvider.getApplicationContext()
    protected lateinit var db: ChronicleDb
    protected lateinit var server: UploadServerEntity
    protected val posts = mutableListOf<List<AndroidSensorSample>>()

    @Before fun setUp() {
        val prefs = context.getSharedPreferences("sensor-uploader-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        EnrollmentTestStores.prefs = prefs
        db = Room.inMemoryDatabaseBuilder(context, ChronicleDb::class.java).allowMainThreadQueries().addCallback(UPLOAD_EVIDENCE_CALLBACK).build()
        EnrollmentTestStores.db = db
        db.nextDecisionSeq()
        db.lifecycleStateDao().upsert(LifecycleStateEntity(QUEUE_CAPTURE_VERSION_KEY, "1", 0))
        val id = db.uploadServerDao().insert(UploadServerEntity(name = "study", url = "https://localhost",
            studyId = "11111111-1111-1111-1111-111111111111", participantId = "p1", sourceRandomDeviceId = "d1"))
        server = db.uploadServerDao().getById(id)!!
        db.recordDecisionDelivery(server, 1, 1)
    }

    @After fun tearDown() {
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
        db.close()
    }

    protected fun sample(id: String, type: String = "accelerometer") = SensorSampleEntry(UUID.nameUUIDFromBytes(id.toByteArray()).toString(),
        type, "2026-10-01T00:00:00Z", "UTC", 1f, 2f, 3f, null, 3)

    protected fun ids(samples: List<AndroidSensorSample>) = samples.mapTo(linkedSetOf()) { it.id }

    protected fun uploader(respond: (List<AndroidSensorSample>) -> UploadReceipt = {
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

    protected fun httpError(status: Int, body: String = "refused"): Nothing =
        throw retrofit2.HttpException(retrofit2.Response.error<Any>(status, body.toResponseBody()))

    protected fun reopen() {
        db.close()
        db = Room.databaseBuilder(context, ChronicleDb::class.java, "burst-retry-test")
            .allowMainThreadQueries().addCallback(UPLOAD_EVIDENCE_CALLBACK).build()
        EnrollmentTestStores.db = db
    }

    protected fun quarantined() = db.localDataQuarantineDao().forSource(UploadQueueTable.SENSOR.tableName)
        .associate { it.sourceId.substringAfterLast(':') to it.reason }

    protected fun newRelease(release: String) = ServerRelease.resendRefusedRows(context, db,
        ResearchErasureFence(context).queuedCaptureWindows(), db.uploadServerDao().getById(server.id)!!, release)

    protected fun burstApi(reply: (SensorUpload, Response.Builder) -> Unit): RestrictedChronicleStudyApi {
        db.runInTransaction { BackupHolds(db, server).observe(BackupResponse("12:3", null, null, false, protobuf = true), false) }
        val client = OkHttpClient.Builder().addInterceptor(BackupResponse.interceptor).addInterceptor { chain ->
            val request = chain.request()
            val upload = SensorUpload.parseFrom(uploadedBodyBytes(request.body))
            val accepted = upload.burstsList.joinToString(",") {
                """{"source":"${it.source.name.lowercase()}","captureSeq":${it.captureSeq},"trimmed":0}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("X-Chronicle-System-ID", "12").header("X-Chronicle-Timeline", "3")
                .header("X-Chronicle-Accepted-LSN", "0/FF")
                .body("""{"accepted":[$accepted],"discarded":[],"settingsVersion":1}""".toResponseBody())
                .also { reply(upload, it) }.build()
        }.build()
        return Retrofit.Builder().baseUrl("https://example.invalid/").client(client)
            .addConverterFactory(MoshiConverterFactory.create(ChronicleJson.moshi))
            .addCallAdapterFactory(ChronicleCallAdapterFactory()).build().create(RestrictedChronicleStudyApi::class.java)
    }

    protected fun elapse(seconds: Long) = org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(seconds))
}

internal class SensorUploadRetryTest : SensorUploadFixture() {
    private fun enrollOnDisk() {
        reopen()
        db.uploadServerDao().insert(server)
        db.nextDecisionSeq()
        db.lifecycleStateDao().upsert(LifecycleStateEntity(QUEUE_CAPTURE_VERSION_KEY, "1", 0))
        db.recordDecisionDelivery(server, 1, 1)
    }

    private fun delayedIds(): List<String> =
        db.openHelper.readableDatabase.query("SELECT value FROM lifecycle_state WHERE key GLOB 'size:wait:*'").use {
            if (!it.moveToFirst()) return emptyList()
            assertEquals(1, it.count)
            val ids = org.json.JSONArray(it.getString(0).split(':', limit = 4).last())
            assertTrue(ids.length() > 0)
            List(ids.length(), ids::getString)
        }

    @Test fun settledHalfLeavesOnlyTheTransportFailureInTheDurableWait() {
        enrollOnDisk()
        val bodies = mutableListOf<SensorUpload>()
        val api = burstApi { upload, response ->
            bodies += upload
            when (bodies.size) {
                1 -> response.code(413).header("Retry-After", "60").body("wait".toResponseBody())
                2 -> response.code(413).body("split".toResponseBody())
                4 -> throw java.io.IOException("lost response")
            }
        }
        fun run() = SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute()
        val rows = listOf(sample("a"), sample("b", "gyroscope"))
        db.sensorSampleDao().insertAll(rows)
        assertEquals(1, run())
        assertEquals(rows.map { it.id }, delayedIds())
        elapse(61)
        assertEquals(1, run())
        assertEquals(listOf(2, 2, 1, 1), bodies.map { it.burstsCount })
        assertEquals(listOf(rows.last().id), delayedIds())
        reopen()
        assertEquals(listOf(rows.last().id), delayedIds())
        assertEquals(0, run())
        assertEquals(bodies[3], bodies[4])
        assertTrue(delayedIds().isEmpty())
    }

    @Test fun erasingWaitMembersPrunesOnlyThoseIdsWithoutResettingTheDeadline() {
        enrollOnDisk()
        val first = sample("a")
        val start = OffsetDateTime.parse(first.timestamp)
        val second = sample("b", "gyroscope").copy(timestamp = start.plusSeconds(1).toString())
        db.sensorSampleDao().insertAll(listOf(first, second))
        val api = burstApi { _, response ->
            response.code(413).header("Retry-After", "60").body("wait".toResponseBody())
        }
        assertEquals(1, SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute())
        fun erase(at: OffsetDateTime) {
            val ms = at.toInstant().toEpochMilli()
            dropQueuedCapturesInside(db, QueueCaptureWindows(listOf(ms..ms), Long.MIN_VALUE, 0, emptyList()))
        }
        fun deadline() = db.openHelper.readableDatabase.query(
            "SELECT observedAt FROM lifecycle_state WHERE key GLOB 'size:wait:*'").use {
            check(it.moveToFirst())
            it.getLong(0)
        }
        val original = deadline()
        elapse(30)
        erase(start)
        assertEquals(listOf(second.id), delayedIds())
        assertEquals(original, deadline())
        reopen()
        erase(start.plusSeconds(1))
        assertTrue(delayedIds().isEmpty())
    }

    @Test fun earlierSplitAcceptanceCannotClearTheOtherHalfsNewWait() {
        enrollOnDisk()
        val bodies = mutableListOf<SensorUpload>()
        val api = burstApi { upload, response ->
            bodies += upload
            when (bodies.size) {
                1, 4 -> response.code(413).header("Retry-After", "60").body("wait".toResponseBody())
                2 -> response.code(413).body("split".toResponseBody())
            }
        }
        fun run() = SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute()
        db.sensorSampleDao().insertAll(listOf(sample("a"), sample("b", "gyroscope")))
        assertEquals(1, run())
        elapse(61)
        assertEquals(1, run())
        assertEquals(listOf(2, 2, 1, 1), bodies.map { it.burstsCount })
        assertEquals(1, db.sensorSampleDao().count())
        reopen()
        elapse(59)
        assertEquals(1, run())
        assertEquals(4, bodies.size)
        elapse(1)
        assertEquals(0, run())
        assertEquals(bodies[3], bodies[4])
        assertEquals(0, db.sensorSampleDao().count())
    }

    @Test fun retryAfterResendsOnlyTheUnsplitRefusedBody() {
        enrollOnDisk()
        val bodies = mutableListOf<SensorUpload>()
        val api = burstApi { upload, response ->
            bodies += upload
            if (bodies.size == 1) response.code(413).header("Retry-After", "60")
                .body("""{"status":413,"type":"tag:chronicle.internal,2026:REQUEST_TOO_LARGE"}""".toResponseBody())
        }
        fun run() = SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute()
        db.sensorSampleDao().insertAll(listOf(sample("a"), sample("b", "gyroscope")))
        assertEquals(1, run())
        reopen()
        db.sensorSampleDao().insertAll(listOf(sample("new")))
        run()
        assertEquals(1, bodies.size)
        elapse(61)
        assertEquals(0, run())
        assertEquals(listOf(2, 2, 1), bodies.map { it.burstsCount })
        assertEquals(bodies.first(), bodies[1])
        assertEquals(0, db.sensorSampleDao().count())
    }

    @Test fun reaccepted413ReplayReplacesTheBackupMarkWithoutCountingANewCapture() {
        newRelease("A")
        val bodies = mutableListOf<SensorUpload>()
        val api = burstApi { upload, response ->
            bodies += upload
            if (bodies.size > 1) response.header("X-Chronicle-Timeline", "4").header("X-Chronicle-Accepted-LSN", "0/123")
            if (bodies.size == 2) response.code(413).body(
                """{"status":413,"type":"tag:chronicle.internal,2026:REQUEST_TOO_LARGE"}""".toResponseBody())
        }
        fun run() = SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute()
        val row = sample("replay")
        db.sensorSampleDao().insertAll(listOf(row))
        val original = UploadQueueEvidence("SENSOR", row.id, 1, 1, queuedByServerMillis = 1790812801000L)
        db.uploadQueueEvidenceDao().put(listOf(original))
        assertEquals(0, run())
        val sql = db.openHelper.readableDatabase
        fun payload() = sql.query("SELECT payload FROM backup_payload").use {
            assertEquals(1, it.count)
            check(it.moveToFirst())
            it.getBlob(0)
        }
        val bytes = payload()
        db.runInTransaction {
            BackupHolds(db, server).observe(BackupResponse("12:4", null, null, false, protobuf = true), false)
        }
        assertEquals(0, run())
        newRelease("B")
        assertEquals(listOf(original), db.uploadQueueEvidenceDao().get("SENSOR", listOf(row.id)))
        assertEquals(0, run())
        assertEquals(0, run())
        assertEquals(List(3) { bodies.first() }, bodies)
        assertTrue(bytes.contentEquals(payload()))
        sql.query("SELECT queueKey,settingsVersion,decisionSeq,queuedByServerMillis,lineage,accepted FROM backup_copy").use {
            assertEquals(1, it.count)
            check(it.moveToFirst())
            assertEquals(listOf("SENSOR:${row.id}", "1", "1", "1790812801000", "12:4", "00000000/00000123"),
                (0..5).map(it::getString))
        }
        assertEquals(1, db.uploadServerDao().getById(server.id)!!.sensorUploadSuccessCount)
        sql.query("SELECT SUM(sensorSamplesUploaded) FROM upload_stats").use {
            check(it.moveToFirst())
            assertEquals(1, it.getInt(0))
        }
    }

    @Test fun temporaryClockHoldAfter413ReleasePreservesTheEntireLiveBurst() {
        newRelease("A")
        val bodies = mutableListOf<SensorUpload>()
        val api = burstApi { upload, response ->
            bodies += upload
            if (bodies.size == 1) response.code(413).body(
                """{"status":413,"type":"tag:chronicle.internal,2026:REQUEST_TOO_LARGE"}""".toResponseBody())
            if (bodies.size == 2) throw java.io.IOException("lost response")
        }
        fun run() = SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute()
        val first = sample("a")
        val start = OffsetDateTime.parse(first.timestamp)
        db.sensorSampleDao().insertAll(listOf(first, sample("b").copy(timestamp = start.plusSeconds(1).toString())))
        assertEquals(0, run())
        newRelease("B")
        assertEquals(1, run())
        val paused = start.toInstant().toEpochMilli() + 10
        val windows = QueueCaptureWindows(listOf(paused..paused), Long.MIN_VALUE, 0,
            listOf(HistoricalClockFrame(paused..paused, 10)))
        dropQueuedCapturesInside(db, windows)
        assertEquals(1, db.sensorSampleDao().count())
        assertEquals(0, run())
        assertEquals(2, bodies.size)
        releaseClockHolds(db, QueueCaptureWindows(emptyList(), Long.MIN_VALUE, 0, emptyList()))
        assertEquals(0, run())
        assertEquals(List(3) { bodies.first() }, bodies)
        assertEquals(0, db.sensorSampleDao().count())
        assertTrue(quarantined().isEmpty())
    }

    @Test fun typed413RetriesTheOriginalBurstOnlyOnRelease() = sizeRefusal(true)
    @Test fun proxy413RetriesAloneDailyThenWeekly() = sizeRefusal(false)

    @Test fun proxyQuarantineAlsoReturnsWhenTheReleaseChanges() = sizeRefusal(false, release = true)

    private fun sizeRefusal(typed: Boolean, release: Boolean = false) {
        newRelease("one")
        val bodies = mutableListOf<SensorUpload>()
        var refuse = true
        val api = burstApi { upload, response ->
            bodies += upload
            if (refuse && upload.burstsList.any { it.source.name.endsWith("ACCELEROMETER") }) {
                val problem = """{"status":413,"type":"tag:chronicle.internal,2026:REQUEST_TOO_LARGE"}"""
                response.code(413).body((if (typed) problem else "<html>proxy</html>").toResponseBody())
            }
        }
        fun run() = SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute()
        db.sensorSampleDao().insertAll(listOf(sample("a"), sample("b"), sample("c", "gyroscope")))
        assertEquals(0, run())
        assertEquals(listOf(2, 1, 1), bodies.map { it.burstsCount })
        assertEquals(2, bodies[1].burstsList.single().deltaNsCount)
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(setOf(if (typed) "SERVER_LIMIT_BELOW_CLIENT_CONTRACT" else "PROXY_SIZE_RETRY"),
            quarantined().values.toSet())
        db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM capture_order WHERE queueKey GLOB 'QUARANTINE:*' AND burstSeq=1").use {
            assertTrue(it.moveToFirst())
            assertEquals(2, it.getInt(0))
        }
        if (typed) {
            elapse(8 * 86400)
            newRelease("one")
            run()
            assertEquals(3, bodies.size)
            newRelease("two")
        } else {
            repeat(7) { day ->
                run()
                assertEquals(3 + day, bodies.size)
                elapse(86401)
                assertEquals(0, run())
                assertEquals(4 + day, bodies.size)
                assertEquals(bodies[1], bodies.last())
            }
            assertEquals(setOf("PROXY_LIMIT_BELOW_CLIENT_CONTRACT"), quarantined().values.toSet())
            elapse(6 * 86400)
            run()
            assertEquals(10, bodies.size)
            if (release) newRelease("two") else elapse(86401)
        }
        refuse = false
        db.sensorSampleDao().insertAll(listOf(sample("later")))
        assertEquals(0, run())
        assertEquals(bodies[1], bodies[bodies.lastIndex - 1])
        assertTrue(quarantined().isEmpty())
        assertEquals(0, db.sensorSampleDao().count())
    }
}

internal class SensorBurstReplayTest : SensorUploadFixture() {
    private fun retryApi(bodies: MutableList<SensorUpload>, timeline: () -> String): RestrictedChronicleStudyApi {
        val client = OkHttpClient.Builder().addInterceptor(BackupResponse.interceptor).addInterceptor { chain ->
            val request = chain.request()
            val reply = run {
                assertEquals("3", request.header(CollectionUploadEvidence.SETTINGS_VERSION_HEADER))
                assertEquals("4", request.header(CollectionUploadEvidence.DECISION_SEQ_HEADER))
                check(request.body?.contentType().toString() == "application/x-protobuf")
                val upload = SensorUpload.parseFrom(uploadedBodyBytes(request.body))
                bodies += upload
                val seq = upload.burstsList.single().captureSeq
                val item = """{"source":"android_sensor_accelerometer","captureSeq":$seq,"trimmed":0}"""
                val accepted = if (bodies.size == 1) "" else item
                """{"accepted":[$accepted],"discarded":[],"settingsVersion":3}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("X-Chronicle-System-ID", "12").header("X-Chronicle-Timeline", timeline())
                .header("X-Chronicle-Accepted-LSN", "0/FF").body(reply.toResponseBody()).build()
        }.build()
        return Retrofit.Builder().baseUrl("https://example.invalid/").client(client)
            .addConverterFactory(MoshiConverterFactory.create(ChronicleJson.moshi))
            .addCallAdapterFactory(ChronicleCallAdapterFactory()).build().create(RestrictedChronicleStudyApi::class.java)
    }

    @Test fun protobufRetryPreservesBurstIdentityBitsAndBackupUntilStrictCoverage() {
        reopen()
        db.uploadServerDao().insert(server)
        db.recordDecisionDelivery(server, 3, 4)
        val first = sample("later").copy(valuesJson = "[-0.0,bits:7fc01234,bits:ff800000]")
        val second = sample("earlier").copy(timestamp = "2026-09-30T23:59:59.999999Z", accuracy = null)
        val old = sample("unknown-evidence")
        val legacy = sample("before-decision-sequences")
        db.sensorSampleDao().insertAll(listOf(old, legacy, first, second))
        db.uploadQueueEvidenceDao().put(listOf(UploadQueueEvidence("SENSOR", legacy.id, 2)))
        db.uploadQueueEvidenceDao().put(listOf(first, second).map { UploadQueueEvidence("SENSOR", it.id, 3, 4) })
        var timeline = "3"
        val advertised = BackupResponse("12:3", null, null, false, protobuf = true)
        db.runInTransaction { BackupHolds(db, server).observe(advertised, false) }
        val bodies = mutableListOf<SensorUpload>()
        val api = retryApi(bodies) { timeline }
        fun run() = SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute()
        assertEquals(1, run())
        assertTrue(posts.isEmpty())
        assertEquals(4, db.sensorSampleDao().count())
        reopen()
        assertEquals(0, run())
        assertEquals(setOf(old.id, legacy.id), db.sensorSampleDao().getOldest(10).map { it.id }.toSet())
        assertEquals(bodies.first(), bodies.last())
        val burst = bodies.first().burstsList.single()
        assertEquals(listOf(0L, -1000L), burst.deltaNsList)
        assertEquals(listOf(3, -128), burst.accuracyList)
        assertEquals(listOf(Int.MIN_VALUE, 1f.toRawBits(), 0x7fc01234, 2f.toRawBits(),
            Float.NEGATIVE_INFINITY.toRawBits(), 3f.toRawBits()), burst.valuesList)
        fun held() = db.openHelper.readableDatabase.query("SELECT item FROM backup_payload").use { rows ->
            buildSet { while (rows.moveToNext()) add(rows.getString(0)) }
        }
        assertEquals(setOf("SENSOR:${first.id}", "SENSOR:${second.id}"), held())
        timeline = "4"
        val replacement = advertised.copy(lineage = "12:4")
        db.runInTransaction {
            BackupHolds(db, server).apply { observe(replacement, false); settle() }
        }
        reopen()
        assertEquals(0, run())
        assertTrue(posts.isEmpty())
        assertEquals(3, bodies.size)
        assertEquals(bodies.first(), bodies.last())
        assertEquals(setOf(old.id, legacy.id), db.sensorSampleDao().getOldest(10).map { it.id }.toSet())
        db.runInTransaction {
            BackupHolds(db, server).apply { observe(replacement.copy(boundary = "00000000/00000100"), false); settle() }
        }
        assertTrue(held().isEmpty())
        db.close()
        assertTrue(context.deleteDatabase("burst-retry-test"))
    }

    @Test fun replayPreservesAnExistingBurstLargerThanTheCurrentReadLimit() {
        replayExistingBurst((0..SENSOR_UPLOAD_BATCH_SIZE).map { sample("large-$it") })
    }

    @Test fun replayChecksTheWireSizeOfOneBurstInsteadOfItsStoredJson() {
        val epoch = UUID.randomUUID().toString()
        val start = OffsetDateTime.parse("2026-10-01T00:00:00.001Z")
        val rows = List(6000) { index ->
            sample("dense-$index").copy(timestamp = start.plusNanos(5_000_000L * index).toString(),
                timezone = "America/Argentina/Buenos_Aires", valuesJson = "[1.0, 2.0, 3.0]",
                serverCaptureStartMillis = 1790812800000L + index * 5,
                serverCaptureEndMillis = 1790812800001L + index * 5, captureClockEpoch = epoch)
        }
        replayExistingBurst(rows, oversizedJson = true)
    }

    private fun replayExistingBurst(rows: List<SensorSampleEntry>, oversizedJson: Boolean = false) {
        db.recordDecisionDelivery(server, 3, 4)
        val sql = db.openHelper.writableDatabase
        val accepted = BackupResponse("12:3", "00000000/000000FF", null, false, protobuf = true)
        db.runInTransaction {
            rows.forEach { sql.execSQL("INSERT INTO capture_order(queueKey) VALUES(?)", arrayOf("SENSOR:${it.id}")) }
            // Model a group bound by an earlier producer without issuing a 6,000-parameter UPDATE.
            if (oversizedJson) sql.execSQL("UPDATE capture_order SET burstSeq=1,burstSize=?", arrayOf(rows.size))
        }
        val original = SensorBursts(db).encode(rows.map { it.toAndroidSensorSample(true) })
        assertTrue(original.contentLength() <= CollectedUploadBody.ROW_BATCH_BUDGET_BYTES)
        db.runInTransaction {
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
        if (oversizedJson) sql.query("SELECT SUM(length(payload)) FROM backup_payload").use {
            assertTrue(it.moveToFirst())
            assertTrue(it.getLong(0) > CollectedUploadBody.ROW_BATCH_BUDGET_BYTES)
        }
        val sent = mutableListOf<ByteArray>()
        val api = Proxy.newProxyInstance(RestrictedChronicleStudyApi::class.java.classLoader,
            arrayOf(RestrictedChronicleStudyApi::class.java)) { _, method, args ->
            check(method.name == "uploadSensorBursts")
            sent += uploadedBodyBytes(args!![3])
            error("lost reply")
        } as RestrictedChronicleStudyApi
        assertEquals(1, SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute())
        assertTrue(uploadedBodyBytes(original).contentEquals(sent.single()))
        sql.query("SELECT COUNT(*) FROM backup_copy WHERE lineage='12:3'").use {
            assertTrue(it.moveToFirst())
            assertEquals(rows.size, it.getInt(0))
        }
    }
}

internal class SensorUploadWorkerDelegateTest : SensorUploadFixture() {
    @Test fun backlogDrainsPastTheFirstBatchInOneRun() {
        db.sensorSampleDao().insertAll((0..SENSOR_UPLOAD_BATCH_SIZE).map { sample("row-$it") })
        assertEquals(0, uploader().execute())
        assertEquals(listOf(SENSOR_UPLOAD_BATCH_SIZE, 1), posts.map { it.size })
        assertEquals(0, db.sensorSampleDao().count())
    }

    @Test fun aBurstAwaitingRetryCannotSwitchToJsonWhenTheServerChanges() {
        db.recordDecisionDelivery(server, 3, 4)
        val row = sample("bound")
        db.sensorSampleDao().insertAll(listOf(row))
        db.uploadQueueEvidenceDao().put(listOf(UploadQueueEvidence("SENSOR", row.id, 3, 4)))
        val advertised = BackupResponse("12:3", null, null, false, protobuf = true)
        db.runInTransaction { BackupHolds(db, server).observe(advertised, false) }
        val first = SensorBursts(db).encode(listOf(row.toAndroidSensorSample(true)))
        db.runInTransaction {
            BackupHolds(db, server).observe(BackupResponse("13:1", null, null, false), false)
        }
        assertTrue(!db.usesSensorBursts(server))
        assertEquals(0, uploader().execute())
        assertTrue(posts.isEmpty())
        assertEquals(listOf(row), db.sensorSampleDao().getOldest(1))
        db.runInTransaction { BackupHolds(db, server).observe(advertised.copy(lineage = "13:1"), false) }
        assertTrue(db.usesSensorBursts(server))
        val retry = SensorBursts(db).encode(listOf(row.toAndroidSensorSample(true)))
        assertTrue(uploadedBodyBytes(first).contentEquals(uploadedBodyBytes(retry)))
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
            UploadReceipt(of(AndroidSensorType.accelerometer), of(AndroidSensorType.gyroscope), 1)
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
        db.collectionModuleStateDao().upsert(CollectionModuleStateEntity(AndroidCollectionSource.UPLOAD_DIAGNOSTICS.id,
            true, ParticipantDecision.ACCEPTED.name, 0, false, 1))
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
