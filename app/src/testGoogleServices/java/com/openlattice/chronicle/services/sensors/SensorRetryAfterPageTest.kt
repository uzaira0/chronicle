package com.openlattice.chronicle.services.sensors

import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.services.upload.SizeRefusals
import com.openlattice.chronicle.api.EnrollmentResponse
import com.openlattice.chronicle.data.PurgeCutoff
import com.openlattice.chronicle.data.MobileParticipationStatus
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.services.upload.applySensorCutoff
import com.openlattice.chronicle.services.upload.sensorCutoffCount
import com.openlattice.chronicle.services.upload.hasOriginalHeldAuthorization
import com.openlattice.chronicle.services.upload.holdUnknownDecision
import java.time.OffsetDateTime
import java.nio.ByteBuffer
import android.os.SystemClock
import android.provider.Settings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import com.openlattice.chronicle.services.upload.decodedUploadBody
import com.openlattice.chronicle.services.upload.pendingReleases
import com.openlattice.chronicle.services.upload.recordDecisionDelivery
import com.openlattice.chronicle.storage.CollectionModuleStateEntity
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.time.ServerClock
import com.openlattice.chronicle.storage.QUEUE_CAPTURE_VERSION_KEY
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.nextDecisionSeq
import android.app.Application
import com.openlattice.chronicle.services.upload.BackupHolds
import com.openlattice.chronicle.services.upload.BackupResponse
import com.openlattice.chronicle.services.upload.uploadedBodyBytes
import com.openlattice.chronicle.sensor.SensorUpload
import com.openlattice.chronicle.serialization.ChronicleCallAdapterFactory
import com.openlattice.chronicle.serialization.ChronicleJson
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.api.RestrictedChronicleStudyApi
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.sensorRetryPage
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UPLOAD_EVIDENCE_CALLBACK
import com.openlattice.chronicle.storage.UploadServerEntity
import java.util.UUID
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
internal abstract class SensorPageFixture {
    protected val context: Context = ApplicationProvider.getApplicationContext()
    protected lateinit var db: ChronicleDb
    protected lateinit var server: UploadServerEntity

    @Before fun setUp() {
        val prefs = context.getSharedPreferences("sensor-uploader-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        EnrollmentTestStores.prefs = prefs
        db = Room.inMemoryDatabaseBuilder(context, ChronicleDb::class.java).allowMainThreadQueries().addCallback(UPLOAD_EVIDENCE_CALLBACK).build()
        EnrollmentTestStores.db = db
        db.collectionModuleStateDao().upsert(CollectionModuleStateEntity(
            AndroidCollectionSource.UPLOAD_DIAGNOSTICS.id, true, "ACCEPTED", null, false, 1))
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

    protected val wireBodies = mutableListOf<ByteArray>()

    protected fun burstApi(reply: (SensorUpload, Response.Builder) -> Unit): RestrictedChronicleStudyApi {
        db.runInTransaction { BackupHolds(db, server).observe(BackupResponse("12:3", null, null, false, protobuf = true), false) }
        val client = OkHttpClient.Builder().addInterceptor(BackupResponse.interceptor).addInterceptor { chain ->
            val request = chain.request()
            val bytes = uploadedBodyBytes(request.body)
            wireBodies.add(bytes)
            val upload = SensorUpload.parseFrom(bytes)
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

    protected val cutoff = PurgeCutoff(UUID.fromString("00112233-4455-6677-8899-aabbccddeeff"),
        OffsetDateTime.parse("2026-10-01T00:00:00Z"))

    protected fun applyCutoff() {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 1)
        val elapsed = SystemClock.elapsedRealtime()
        val clock = ServerClock.of(context)
        clock.measure(cutoff.cutoffAt.toInstant(), elapsed, elapsed)
        db.applySensorCutoff(server, cutoff, clock)
    }

    protected fun observed(id: String): SensorSampleEntry {
        val clock = ServerClock.of(context)
        val at = checkNotNull(clock.serverUpperBoundNow()) + 1
        return sample(id).copy(serverCaptureStartMillis = at, serverCaptureEndMillis = at,
            captureClockEpoch = checkNotNull(clock.captureClockEpochNow()))
    }

    protected fun Response.Builder.reject(upload: SensorUpload, reason: String = "CUTOFF_UNRESOLVED", index: Boolean = false) {
        val first = upload.burstsList.first()
        val address = if (index) """"index":0""" else """"id":"${first.source.name.lowercase()}:${first.captureSeq}""""
        code(400).body("""{"code":"${UploadLimits.UPLOAD_ROW_REJECTED_CODE}","message":"refused",
            "rejectedRows":[{$address,"reason":"$reason"}]}""".toResponseBody())
    }

    protected fun execute(api: RestrictedChronicleStudyApi) =
        SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute()
}

internal class SensorCutoffPageTest : SensorPageFixture() {
    @Test fun enrollmentAndStatusReadTheSameOperationAndLegacyEnrollmentHasNoCutoff() {
        val id = UUID.randomUUID()
        val notice = """{"operationId":"${cutoff.operationId}","cutoffAt":"${cutoff.cutoffAt}"}"""
        val adapter = ChronicleJson.moshi.adapter(EnrollmentResponse::class.java)
        assertEquals(cutoff, adapter.fromJson("""{"chronicleId":"$id","purgeCutoff":$notice}""")!!.purgeCutoff)
        assertEquals(null, adapter.fromJson("\"$id\"")!!.purgeCutoff)
        assertEquals(cutoff, ChronicleJson.moshi.adapter(MobileParticipationStatus::class.java).fromJson(
            """{"participationStatus":"ENROLLED","serverTime":"${cutoff.cutoffAt}","purgeCutoff":$notice}""")!!.purgeCutoff)
    }

    @Test fun cutoffHoldKeepsOnlyNamedBurstAndDoesNotBlockTheNextSourceOrRetryBlindly() {
        val old = sample("held")
        val other = sample("unaffected", "gyroscope")
        db.sensorSampleDao().insertAll(listOf(old, other))
        val api = burstApi { upload, response -> if (wireBodies.size == 1) response.reject(upload) }
        repeat(2) { assertEquals(0, execute(api)) }
        assertEquals(2, wireBodies.size)
        assertEquals(listOf(old), db.sensorSampleDao().getOldest(10))
        assertEquals(0, db.localDataQuarantineDao().count("sensor_samples"))
        assertEquals(1, db.sensorCutoffCount(server))
        applyCutoff()
        assertEquals(0, execute(api))
        assertEquals(2, wireBodies.size)
        assertEquals(1, db.sensorSampleDao().count())
    }

    @Test fun heldWhollyBeforeCutoffIsDeletedOnceOnlyByItsOwnAuthenticatedNotice() {
        db.sensorSampleDao().insertAll(List(2) { sample("early-$it").copy(timestamp = "2026-09-30T23:59:59.999999999Z") })
        val api = burstApi { upload, response -> response.reject(upload, index = true) }
        assertEquals(0, execute(api))
        val clock = ServerClock.of(context)
        db.applySensorCutoff(server.copy(participantId = "other"), cutoff, clock)
        db.applySensorCutoff(server.copy(url = "https://other.invalid"), cutoff, clock)
        assertEquals(2, db.sensorSampleDao().count())
        repeat(2) { db.applySensorCutoff(server, cutoff, clock) }
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(0, db.sensorCutoffCount(server))
        assertEquals(1L, db.pendingReleases(server)!!.lossCounts.single().lossCount)
    }

    @Test fun retiredReplayUsesOriginalNanosecondsAndKeepsTheExactCutoffReading() {
        val equal = sample("at-cutoff").copy(timestamp = "2026-10-01T00:00:00.123456Z")
        val before = sample("before-cutoff", "gyroscope").copy(timestamp = "2026-10-01T00:00:00.123455999Z")
        val notice = cutoff.copy(cutoffAt = OffsetDateTime.parse(equal.timestamp))
        val api = burstApi { upload, response ->
            if (wireBodies.size > 1) {
                response.header("X-Chronicle-Timeline", "4")
                response.reject(upload)
            }
        }
        db.sensorSampleDao().insertAll(listOf(equal, before))
        assertEquals(0, execute(api))
        db.runInTransaction {
            BackupHolds(db, server).observe(BackupResponse("12:4", null, null, false, protobuf = true), false)
        }
        assertEquals(0, execute(api))
        assertEquals(2, db.sensorCutoffCount(server))
        repeat(2) { db.applySensorCutoff(server, notice, ServerClock.of(context)) }
        assertEquals(1, db.sensorCutoffCount(server))
        val remaining = db.openHelper.readableDatabase.query("SELECT item FROM backup_payload WHERE item GLOB 'SENSOR:*'").use {
            buildList { while (it.moveToNext()) add(it.getString(0)) }
        }
        assertEquals(listOf("SENSOR:${equal.id}"), remaining)
        assertEquals(1L, db.pendingReleases(server)!!.lossCounts.single().lossCount)
        assertEquals(0, execute(api))
        assertEquals(3, wireBodies.size)
    }

    @Test fun heldUnknownDecisionIsNeverConsumedByCutoff() {
        db.sensorSampleDao().insertAll(listOf(sample("old").copy(timestamp = "2026-09-30T23:59:59Z")))
        assertEquals(0, execute(burstApi { upload, response -> response.reject(upload) }))
        db.holdUnknownDecision(server, 1, 1)
        applyCutoff()
        assertEquals(1, db.sensorSampleDao().count())
        assertEquals(1, db.sensorCutoffCount(server))
    }

    @Test fun postFloorCaptureResendsOriginalBurstOnceWithNetworkOrderOperationAtCutoffEquality() {
        applyCutoff()
        db.sensorSampleDao().insertAll(listOf(observed("eligible")))
        db.applySensorCutoff(server, cutoff, ServerClock.of(context))
        val api = burstApi { upload, response -> if (wireBodies.size == 1) response.reject(upload) }
        assertEquals(0, execute(api))
        val (first, second) = wireBodies.map { SensorUpload.parseFrom(it).burstsList.single() }
        assertFalse(first.hasErasureOperationId())
        assertEquals(first, second.toBuilder().clearErasureOperationId().build())
        val bytes = ByteBuffer.wrap(second.erasureOperationId.toByteArray())
        assertEquals(cutoff.operationId, UUID(bytes.long, bytes.long))
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(0, db.sensorCutoffCount(server))
    }

    @Test fun repeatedNoticeOnAnotherBootPreservesProofForAnOutstandingReading() {
        applyCutoff()
        val older = observed("first-boot")
        db.sensorSampleDao().insertAll(listOf(older))
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 2)
        val clock = ServerClock.of(context)
        val elapsed = SystemClock.elapsedRealtime()
        clock.measure(cutoff.cutoffAt.toInstant().plusSeconds(60), elapsed, elapsed)
        db.applySensorCutoff(server, cutoff, clock)
        assertTrue(older.captureClockEpoch != clock.captureClockEpochNow())
        val api = burstApi { upload, response -> if (wireBodies.size == 1) response.reject(upload) }
        assertEquals(0, execute(api))
        assertEquals(2, wireBodies.size)
        assertTrue(SensorUpload.parseFrom(wireBodies.last()).burstsList.single().hasErasureOperationId())
        assertEquals(0, db.sensorSampleDao().count())
    }

    @Test fun sameSeriesCannotMixAnEligibleReadingWithThePreNoticeBacklog() {
        db.sensorSampleDao().insertAll(listOf(sample("earlier")))
        applyCutoff()
        db.sensorSampleDao().insertAll(listOf(observed("later")))
        val api = burstApi { upload, response ->
            if (!upload.burstsList.first().hasErasureOperationId()) response.reject(upload)
        }
        assertEquals(0, execute(api))
        val requests = wireBodies.map { SensorUpload.parseFrom(it) }
        assertEquals(listOf(2, 1, 1), requests.map { it.burstsCount })
        assertTrue(requests.last().burstsList.single().hasErasureOperationId())
        assertEquals(listOf(sample("earlier")), db.sensorSampleDao().getOldest(10))
    }

    @Test fun conflictingNoticeRevokesAProofWaitingForTransportRetry() {
        applyCutoff()
        db.sensorSampleDao().insertAll(listOf(observed("pending")))
        val api = burstApi { upload, response ->
            if (wireBodies.size == 1) response.reject(upload) else response.code(503).body("later".toResponseBody())
        }
        assertEquals(1, execute(api))
        assertEquals(2, wireBodies.size)
        db.applySensorCutoff(server, cutoff.copy(operationId = UUID.randomUUID()), ServerClock.of(context))
        assertEquals(0, execute(api))
        assertEquals(2, wireBodies.size)
        assertEquals(1, db.sensorCutoffCount(server))
    }

    @Test fun delayedOldCaptureAndRejectedProofRemainHeldAcrossPolls() {
        applyCutoff()
        db.sensorSampleDao().insertAll(listOf(sample("late")))
        val api = burstApi { upload, response -> response.reject(upload) }
        assertEquals(0, execute(api))
        assertEquals(1, wireBodies.size)
        db.sensorSampleDao().insertAll(listOf(observed("known")))
        assertEquals(0, execute(api))
        assertEquals(3, wireBodies.size)
        assertTrue(SensorUpload.parseFrom(wireBodies.last()).burstsList.single().hasErasureOperationId())
        db.applySensorCutoff(server, cutoff, ServerClock.of(context))
        assertEquals(0, execute(api))
        assertEquals(3, wireBodies.size)
        assertEquals(2, db.sensorCutoffCount(server))
    }

    @Test fun provenBeforeIsQuarantinedAndAcceptedTrimCountsOnlyTheRemovedReadings() {
        db.sensorSampleDao().insertAll(listOf(sample("before")))
        val api = burstApi { upload, response ->
            if (wireBodies.size == 1) response.reject(upload, "BEFORE_ERASURE_CUTOFF")
            else {
                val burst = upload.burstsList.single()
                response.body("""{"accepted":[{"source":"${burst.source.name.lowercase()}","captureSeq":${burst.captureSeq},
                    "trimmed":1}],"discarded":[],"settingsVersion":1}""".toResponseBody())
            }
        }
        assertEquals(0, execute(api))
        assertEquals("UPLOAD_REJECTED:BEFORE_ERASURE_CUTOFF", db.localDataQuarantineDao().forSource("sensor_samples").single().reason)
        db.sensorSampleDao().insertAll(listOf(sample("a"), sample("b")))
        assertEquals(0, execute(api))
        assertEquals(1L, db.pendingReleases(server)!!.lossCounts.single().lossCount)
        assertEquals(1, db.uploadServerDao().getById(server.id)!!.sensorUploadSuccessCount)
        assertEquals(1, db.uploadStatsDao().getRecentStats(server.id, 1).single().sensorSamplesUploaded)
        assertEquals(0, db.sensorSampleDao().count())
    }

    @Test fun trimmedBurstReplaysEveryOriginalMemberWithoutRepeatingDeliveriesOrLosses() {
        db.sensorSampleDao().insertAll(listOf(sample("later").copy(timestamp = "2026-10-01T00:00:01Z"), sample("earlier")))
        val api = burstApi { upload, response ->
            val burst = upload.burstsList.single()
            assertEquals(2, burst.deltaNsCount)
            if (wireBodies.size > 1) response.header("X-Chronicle-Timeline", "4")
            response.body("""{"accepted":[{"source":"${burst.source.name.lowercase()}","captureSeq":${burst.captureSeq},
                "trimmed":1}],"discarded":[],"settingsVersion":1}""".toResponseBody())
        }
        fun assertTotals() {
            assertEquals(0, db.sensorSampleDao().count())
            assertEquals(1, db.uploadServerDao().getById(server.id)!!.sensorUploadSuccessCount)
            assertEquals(1, db.uploadStatsDao().getRecentStats(server.id, 1).single().sensorSamplesUploaded)
            assertEquals(1L, checkNotNull(db.pendingReleases(server)).lossCounts.single().lossCount)
        }
        assertEquals(0, execute(api))
        assertTotals()
        db.runInTransaction {
            BackupHolds(db, server).observe(BackupResponse("12:4", null, null, false, protobuf = true), false)
        }
        assertEquals(0, execute(api))
        assertEquals(2, wireBodies.size)
        org.junit.Assert.assertArrayEquals(wireBodies.first(), wireBodies.last())
        assertTotals()
    }
}

internal class SensorRetryAfterPageTest : SensorPageFixture() {
    @Test fun jsonSensorRetryLoadsSavedOrderBeforeOrdinaryRowsAndExcludesAssignedBursts() {
        val rows = listOf(sample("older"), sample("first"), sample("second"), sample("burst"))
        db.sensorSampleDao().insertAll(rows)
        db.openHelper.writableDatabase.execSQL("UPDATE capture_order SET burstSeq=seq,burstSize=1 WHERE queueKey=?",
            arrayOf("SENSOR:" + rows.last().id))
        SizeRefusals(db, server, UploadQueueTable.SENSOR, ServerClock.of(context))
            .waitFor(1000L, listOf(rows[2].id, rows[3].id, rows[1].id))
        elapse(2)
        val posted = mutableListOf<List<String>>()
        val api = java.lang.reflect.Proxy.newProxyInstance(RestrictedChronicleStudyApi::class.java.classLoader,
            arrayOf(RestrictedChronicleStudyApi::class.java)) { _, method, args ->
            check(method.name == "uploadAndroidSensorDataReceipt")
            val samples = decodedUploadBody<List<AndroidSensorSample>>(args!![3])
            posted.add(samples.map { it.id.toString() })
            UploadReceipt(samples.map { it.id }.toSet(), emptySet(), 1)
        } as RestrictedChronicleStudyApi
        assertEquals(0, SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute())
        assertEquals(listOf(listOf(rows[2].id, rows[1].id), listOf(rows[0].id)), posted)
    }

    @Test fun savedIdsCannotRestoreErasedOrUnauthorizedMembersOrSplitTheirBursts() {
        val rows = listOf(sample("a"), sample("b"), sample("c", "gyroscope"))
        db.sensorSampleDao().insertAll(rows)
        SensorBursts(db).encode(rows.map { it.toAndroidSensorSample(true) })
        val ids = rows.map { it.id }
        assertEquals(rows.take(2), db.sensorRetryPage(ids, listOf("gyroscope")))
        db.recordDecisionDelivery(server, 1, 2)
        db.openHelper.writableDatabase.execSQL("UPDATE upload_queue_evidence SET decisionSeq=2 WHERE rowId=?", arrayOf(ids.first()))
        assertEquals(rows.takeLast(1), db.sensorRetryPage(ids, emptyList()))
        db.sensorSampleDao().deleteByIds(listOf(ids.first()))
        assertEquals(rows.takeLast(1), db.sensorRetryPage(ids, emptyList()))
        db.openHelper.writableDatabase.execSQL("DELETE FROM upload_queue_evidence WHERE rowId=?", arrayOf(ids.last()))
        assertEquals(emptyList<SensorSampleEntry>(), db.sensorRetryPage(ids, emptyList()))
    }

    @Test fun interleavedSensorsRetryInOriginalWireOrder() {
        val bodies = mutableListOf<SensorUpload>()
        val api = burstApi { upload, response ->
            bodies += upload
            if (bodies.size == 1) response.code(413).header("Retry-After", "60").body("wait".toResponseBody())
        }
        db.sensorSampleDao().insertAll(listOf(sample("a"), sample("b", "gyroscope").copy(timestamp = "2026-10-01T00:00:01Z"),
            sample("c").copy(timestamp = "2026-10-01T00:00:31Z")))
        fun run() = SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute()
        assertEquals(1, run())
        elapse(61)
        assertEquals(0, run())
        assertEquals(listOf(3, 3), bodies.map { it.burstsCount })
        org.junit.Assert.assertArrayEquals(wireBodies.first(), wireBodies.last())
    }

    @Test fun terminalReplayDiscardClearsOnlyTheRetiredCopyAndNeverCountsAnotherDelivery() =
        terminalReplayDiscard(proxyHold = false)

    @Test fun terminalReplayDiscardAfterProxyHoldAlsoClearsThePendingBackupCopy() =
        terminalReplayDiscard(proxyHold = true)

    private fun terminalReplayDiscard(proxyHold: Boolean) {
        val api = burstApi { upload, response ->
            if (proxyHold && wireBodies.size == 2) {
                response.header("X-Chronicle-Timeline", "4").code(413).body("proxy".toResponseBody())
            } else if (wireBodies.size > 1) {
                val burst = upload.burstsList.single()
                val reason = """{"source":"${burst.source.name.lowercase()}","captureSeq":${burst.captureSeq},"reason":"ERASED"}"""
                response.header("X-Chronicle-Timeline", "4")
                    .body("""{"accepted":[],"discarded":[$reason],"settingsVersion":1,"decisionSeq":1}""".toResponseBody())
            }
        }
        db.sensorSampleDao().insertAll(listOf(sample("replay")))
        fun run() = SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute()
        assertEquals(0, run())
        db.runInTransaction {
            BackupHolds(db, server).observe(BackupResponse("12:4", null, null, false, protobuf = true), false)
        }
        val sql = db.openHelper.readableDatabase
        fun count(table: String) = sql.query("SELECT count(*) FROM $table").use { check(it.moveToFirst()); it.getInt(0) }
        if (proxyHold) {
            assertEquals(0, run())
            assertEquals(1, count("backup_copy WHERE accepted IS NULL"))
            assertEquals(1, db.localDataQuarantineDao().count("sensor_samples"))
            assertEquals(null, db.pendingReleases(server))
            elapse(86_401)
        }
        assertEquals(0, run())
        assertEquals(0, run())
        assertEquals(if (proxyHold) 3 else 2, wireBodies.size)
        assertEquals(1, db.uploadServerDao().getById(server.id)!!.sensorUploadSuccessCount)
        assertEquals(1L, checkNotNull(db.pendingReleases(server)).lossCounts.single().lossCount)
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(0, db.localDataQuarantineDao().count("sensor_samples"))
        assertEquals(0, count("backup_copy"))
        assertEquals(0, count("backup_payload"))
        assertEquals(0, count("capture_order WHERE queueKey GLOB 'SENSOR:*'"))
        assertEquals(0, count("lifecycle_state WHERE key GLOB 'size:*'"))
    }

    @Test fun oldOrMismatchedDecisionEchoHoldsEveryMemberWithoutCountingDeletionOrDelivery() {
        val api = burstApi { upload, response ->
            val burst = upload.burstsList.single()
            val reason = """{"source":"${burst.source.name.lowercase()}","captureSeq":${burst.captureSeq},"reason":"NOT_CONSENTED"}"""
            val echo = if (wireBodies.size == 1) "" else ""","decisionSeq":2"""
            response.body("""{"accepted":[],"discarded":[$reason],"settingsVersion":1$echo}""".toResponseBody())
        }
        fun run() = SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute()
        for (attempt in 1..2) {
            db.sensorSampleDao().insertAll(listOf(sample("a-$attempt"), sample("b-$attempt")))
            assertEquals(0, run())
            assertEquals(0, run())
            assertEquals(attempt, wireBodies.size)
            val held = db.localDataQuarantineDao().forSource("sensor_samples")
            assertEquals(2 * attempt, held.size)
            held.forEach {
                assertEquals("SERVER_DISCARDED_CAPTURE:UNPROVEN_NOT_CONSENTED", it.reason)
                org.junit.Assert.assertTrue(hasOriginalHeldAuthorization(db, it.id))
            }
            assertEquals(null, db.pendingReleases(server))
            assertEquals(0, db.uploadServerDao().getById(server.id)!!.sensorUploadSuccessCount)
        }
    }

    @Test fun exactBurstDiscardDeletesEveryMemberAndCountsOneWireRecord() {
        val api = burstApi { upload, response ->
            val burst = upload.burstsList.single()
            val reason = """{"source":"${burst.source.name.lowercase()}","captureSeq":${burst.captureSeq},"reason":"NOT_CONSENTED"}"""
            response.body("""{"accepted":[],"discarded":[$reason],"settingsVersion":1,"decisionSeq":1}""".toResponseBody())
        }
        db.sensorSampleDao().insertAll(listOf(sample("a"), sample("b")))
        fun run() = SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute()
        assertEquals(0, run())
        assertEquals(0, run())
        assertEquals(1, wireBodies.size)
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(0, db.localDataQuarantineDao().count("sensor_samples"))
        assertEquals(0, db.uploadServerDao().getById(server.id)!!.sensorUploadSuccessCount)
        val loss = checkNotNull(db.pendingReleases(server)).lossCounts.single()
        assertEquals("android_sensor_accelerometer", loss.source)
        assertEquals("deleted", loss.reason)
        assertEquals(1L, loss.lossCount)
    }

    @Test fun dueProxyBurstCannotDisplacePartOfTheDelayedRequest() {
        val bodies = mutableListOf<SensorUpload>()
        val api = burstApi { upload, response ->
            bodies += upload
            when (bodies.size) {
                1 -> response.code(413).body("proxy".toResponseBody())
                2 -> response.code(413).header("Retry-After", "60").body("wait".toResponseBody())
            }
        }
        fun run() = SensorUploadWorkerDelegate(context, db, restrictedApiFor = { api }).execute()
        val dao = db.sensorSampleDao()
        dao.insertAll(listOf(sample("older")))
        assertEquals(0, run())
        assertEquals(1, db.localDataQuarantineDao().forSource("sensor_samples").size)
        elapse(86_370)
        dao.insertAll(List(500) { sample("row-$it", if (it < 250) "accelerometer" else "gyroscope") })
        assertEquals(1, run())
        assertEquals(listOf(250, 250), bodies[1].burstsList.map { it.deltaNsCount })
        dao.insertAll(listOf(sample("newer")))
        elapse(61)
        assertEquals(0, run())
        assertEquals(listOf(1, 2, 2, 1, 1), bodies.map { it.burstsCount })
        assertEquals(bodies[1], bodies[2])
        assertEquals(bodies[0], bodies[3])
        assertEquals(0, dao.count())
    }
}
