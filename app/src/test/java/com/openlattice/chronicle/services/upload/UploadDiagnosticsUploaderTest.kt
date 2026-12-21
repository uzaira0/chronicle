package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.collection.state.eraseModuleAuxiliaryState
import com.openlattice.chronicle.storage.DiagnosticDeliveryState
import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.collection.core.ObservationScope
import com.openlattice.chronicle.collection.usage.UsagePollOutcome
import com.openlattice.chronicle.services.usage.UsageCoverage
import com.openlattice.chronicle.services.usage.recordUsageCoverage
import com.openlattice.chronicle.api.CollectedUploadHeaders
import com.openlattice.chronicle.audit.studyApi
import com.openlattice.chronicle.collection.AndroidCaptureHoldReason
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.LocalDataQuarantineEntity
import com.openlattice.chronicle.storage.UploadDiagnosticEntity
import com.openlattice.chronicle.storage.UploadServerEntity
import java.net.HttpURLConnection
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import com.openlattice.chronicle.android.ChronicleSample
import com.openlattice.chronicle.android.fromInteractionType
import com.openlattice.chronicle.api.ChronicleStudyApi
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.utils.Utils
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import retrofit2.HttpException
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class UploadDiagnosticsUploaderTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: ChronicleDb
    private lateinit var server: UploadServerEntity

    @Before fun setup() {
        db = EnrollmentTestStores.install(context, enrolled = true)
        server = db.uploadServerDao().getConfiguredServer()!!
    }
    @After fun close() { db.close(); EnrollmentTestStores.db = null; EnrollmentTestStores.prefs = null }

    @Test fun declinedDiagnosticsBlockBothRecordingAndDelivery() = onPersistenceWorker {
        val store = LocalUploadDiagnosticsStore.of(context)
        val source = AndroidCollectionSource.UPLOAD_DIAGNOSTICS
        val dao = db.collectionModuleStateDao()
        val accepted = checkNotNull(dao.get(source.id))
        store.recordFailure(LocalUploadModuleFamily.APP_RUNTIME, IllegalStateException())
        assertEquals(1, store.pending().size)
        dao.upsert(accepted.copy(decision = "DECLINED"))
        db.recordDeletions(server, mapOf(("battery" to "STOP") to 2))
        assertEquals(null, db.pendingReleases(server))
        store.recordFailure(LocalUploadModuleFamily.APP_RUNTIME, IllegalStateException())
        assertEquals(1, store.pending().size)
        assertEquals(0, UploadDiagnosticsUploader(context, db).execute { throw it })
        assertEquals(1, store.pending().size)
        eraseModuleAuxiliaryState(context, source)
        assertTrue(store.pending().isEmpty())
    }

    @Test fun delayedEmptyPollQueuesOneIntervalWithNoLossCounter() = onPersistenceWorker {
        val start = OffsetDateTime.parse("2026-10-08T12:00:00Z")
        val end = start.plusDays(11)
        val poll = UsagePollOutcome(ChronicleData(emptyList()), end.toInstant().toEpochMilli(),
            start.toInstant().toEpochMilli())
        val scope = ObservationScope("fixture", poll.queriedFrom)
        val store = LocalUploadDiagnosticsStore.of(context)
        assertThrows(IllegalStateException::class.java) {
            db.runInTransaction<Unit> {
                db.recordUsageCoverage(scope, poll, UsageCoverage(null, null))
                error("failed checkpoint commit")
            }
        }
        assertTrue(store.pending().isEmpty())
        db.runInTransaction { db.recordUsageCoverage(scope, poll, UsageCoverage(null, null)) }
        val event = store.toWireEvents(store.pending()).single()
        assertEquals("USAGE_HISTORY_EXPIRED", event.recognizedIssueCode().name)
        assertEquals("USAGE_LIFECYCLE", event.moduleFamily)
        assertEquals(start, event.firstOccurredAt)
        assertEquals(end, event.lastOccurredAt)
        assertEquals(1, event.count)
        assertEquals(null, db.pendingReleases(server))
    }

    @Test fun stopTotalExcludesOtherEnrollmentsAndOtherReasons() = onPersistenceWorker {
        assertEquals(0L, PendingUploadCounter.deletedAtStop(context, db))
        db.runInTransaction {
            db.recordDeletions(server, mapOf(("battery" to "STOP") to 2, ("battery" to "NOT_CONSENTED") to 7))
            db.recordDeletions(server, mapOf(("sensor" to "STOP") to 3))
            db.recordDeletions(server.copy(id = server.id + 1), mapOf(("battery" to "STOP") to 11))
        }
        assertEquals(5L, PendingUploadCounter.deletedAtStop(context, db))
        db.uploadServerDao().setEnabled(server.id, false)
        assertEquals(5L, PendingUploadCounter.deletedAtStop(context, db))
    }

    @Test fun unreadableReleaseDateLeavesTheCounterQueuedAndReportsFailure() = onPersistenceWorker {
        val count = LifecycleStateEntity("dropped:${server.backupDestination}:2026-02-30:battery", "1", 0L)
        db.lifecycleStateDao().upsert(count)
        val failures = mutableListOf<Exception>()
        assertEquals(1, UploadDiagnosticsUploader(context, db).execute { failures.add(it) })
        assertEquals(1, failures.size)
        assertEquals(count, db.lifecycleStateDao().get(count.key))
    }

    @Test fun releaseOnlyUploadRequiresBothReceiptAndMarkAndReplaysOnReplacement() = onPersistenceWorker {
        val sql = db.openHelper.writableDatabase
        val mark = BackupResponse("17:2", "00000001/000000FF", "00000000/000000AB", false)
        db.runInTransaction {
            val holds = BackupHolds(db, server)
            holds.observe(mark, true)
            holds.save(BackupRow("BATTERY:b", "BATTERY:b", 0, listOf(AndroidCollectionSource.BATTERY)),
                "2026-02-03T01:00:00+02:00", byteArrayOf(1), null, null, mark)
            assertEquals(1, db.releasePage(true))
        }
        val batch = checkNotNull(db.pendingReleases(server))
        val span = batch.releaseSpans.single()
        val counter = batch.lossCounts.single()
        assertEquals("android_battery", span.source)
        assertEquals("1/FF", span.acceptMark)
        assertEquals("0/AB", span.coveredThroughAtRelease)
        assertEquals("17", span.acceptSystemIdentifier)
        assertEquals(2, span.acceptTimeline)
        assertEquals("2026-02-02", counter.day.toString())
        assertEquals("released_unconfirmed", counter.reason)
        assertEquals(1L, counter.counterSequence)
        val receipt = """{"acceptedIds":["${span.id}"],"discardedIds":[],"settingsVersion":0}"""
        MockWebServer().use { mock ->
            fun marked() = MockResponse().setHeader("X-Chronicle-System-ID", "17")
                .setHeader("X-Chronicle-Timeline", "2").setHeader("X-Chronicle-Accepted-LSN", "2/FF")
            mock.enqueue(MockResponse().setBody(receipt))
            mock.enqueue(marked().setBody("""{"acceptedIds":[],"discardedIds":[],"settingsVersion":0}"""))
            mock.enqueue(marked().setBody("""{"acceptedIds":["${span.id}"],"discardedIds":[]}"""))
            val api = Utils.createRetrofitAdapter(mock.url("/").toString()).create(ChronicleStudyApi::class.java)
            EnrollmentTestStores.installApi(api).use {
                val uploader = UploadDiagnosticsUploader(context, db)
                repeat(2) {
                    assertEquals(1, uploader.execute())
                    assertEquals(batch, db.pendingReleases(server))
                }
                assertEquals(0, uploader.execute())
                assertEquals(null, db.pendingReleases(server))
            }
            repeat(3) {
                val request = mock.takeRequest()
                assertTrue(request.path!!.endsWith("/android/release-diagnostics"))
                assertNull(request.getHeader("Content-Encoding"))
                val json = request.body.readUtf8()
                assertEquals(batch, ChronicleJson.adapter<com.openlattice.chronicle.collection.AndroidReleaseDiagnostics>(
                    batch.javaClass).fromJson(json))
            }
        }
        db.runInTransaction {
            BackupHolds(db, server).apply { observe(BackupResponse("17:3", null, null, false), false); settle() }
        }
        assertEquals(batch, db.pendingReleases(server))
        db.confirmReleases(server, batch, UploadReceipt(setOf(span.id), emptySet(), 0),
            mark.copy(lineage = "17:3", release = true))
        assertEquals(null, db.pendingReleases(server))
        sql.query("SELECT count(*) FROM release_span").use { assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)) }
        sql.query("SELECT releasedUnconfirmed FROM release_count").use {
            assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0)); assertTrue(!it.moveToNext())
        }
    }

    @Test fun pressureRetainsDroppedTotalsAndThePendingDiagnostic() = onPersistenceWorker {
        val store = LocalUploadDiagnosticsStore.of(context)
        val at = OffsetDateTime.parse("2026-02-03T01:00:00+02:00")
        store.recordOperational(LocalUploadModuleFamily.INTERACTION, LocalOperationalIssue.LOCAL_BUFFER_OVERFLOW, 3, at)
        store.recordOperational(LocalUploadModuleFamily.INTERACTION, LocalOperationalIssue.LOCAL_SHUTDOWN_DROPPED, 2, at)
        val events = store.pending()
        assertEquals(2, events.size)
        val loss = checkNotNull(db.pendingReleases(server)).lossCounts.single()
        assertEquals("dropped", loss.reason)
        assertEquals(5L, loss.lossCount)
        assertEquals(5L, loss.counterSequence)
        db.runInTransaction {
            val mark = BackupResponse("17:2", "00000001/000000FF", null, false)
            val holds = BackupHolds(db, server)
            holds.observe(mark, true)
            holds.save(BackupRow("ACK:old", "ACK:old", 0, listOf(AndroidCollectionSource.UPLOAD_DIAGNOSTICS)),
                at.toString(), byteArrayOf(1), 1, 2, mark)
            assertEquals(1, db.releasePage(true))
        }
        val report = checkNotNull(db.pendingReleases(server))
        assertEquals(loss, report.lossCounts.single { it.reason == "dropped" })
        assertEquals(1L, report.lossCounts.single { it.reason == "released_unconfirmed" }.lossCount)
        assertEquals(null, db.pendingReleases(server.copy(id = server.id + 1)))
        assertEquals(events, store.pending())
    }

    @Test fun onlyDefiniteDropsAdvanceDailySourceTotalsAndLateReceiptsCannotHideNewLoss() = onPersistenceWorker {
        val store = LocalUploadDiagnosticsStore.of(context)
        val at = OffsetDateTime.parse("2026-02-03T01:00:00+02:00")
        store.recordOperational(LocalUploadModuleFamily.INTERACTION, LocalOperationalIssue.LOCAL_WRITE_FAILED, 4, at)
        store.recordOperational(LocalUploadModuleFamily.USAGE_LIFECYCLE, LocalOperationalIssue.COLLECTION_ACCESS_MISSING, 1, at)
        assertEquals(null, db.pendingReleases(server))
        store.recordOperational(LocalUploadModuleFamily.INTERACTION, LocalOperationalIssue.LOCAL_BUFFER_OVERFLOW, 3, at)
        val first = checkNotNull(db.pendingReleases(server))
        val loss = first.lossCounts.single()
        assertEquals("dropped", loss.reason)
        assertEquals("android_accessibility_interaction", loss.source)
        assertEquals("2026-02-02", loss.day.toString())
        assertEquals(3L, loss.lossCount)
        assertTrue(first.releaseSpans.isEmpty())
        store.recordOperational(LocalUploadModuleFamily.INTERACTION, LocalOperationalIssue.LOCAL_SHUTDOWN_DROPPED, 2, at)
        val receipt = UploadReceipt(emptySet(), emptySet(), 0)
        val mark = BackupResponse("17:2", "00000001/000000FF", null, false)
        db.confirmReleases(server, first, receipt, mark)
        val later = checkNotNull(db.pendingReleases(server))
        assertEquals(loss.copy(lossCount = 5, counterSequence = 5), later.lossCounts.single())
        db.confirmReleases(server, later, receipt, mark)
        assertEquals(null, db.pendingReleases(server))
    }

    @Test fun operationalEventsAcceptAnOmittedRevisionButRejectResearchMetadata() = onPersistenceWorker {
        val row = rows(1).single()
        MockWebServer().use { mock ->
            mock.enqueue(MockResponse().setBody("""{"acceptedIds":["${row.id}"],"discardedIds":[],"settingsVersion":1}"""))
            mock.enqueue(MockResponse().setBody("""{"acceptedIds":["${row.id}"],"discardedIds":[]}"""))
            val api = Utils.createRetrofitAdapter(mock.url("/").toString()).create(ChronicleStudyApi::class.java)
            EnrollmentTestStores.installApi(api).use {
                val uploader = UploadDiagnosticsUploader(context, db)
                assertEquals(1, uploader.execute())
                assertEquals(DiagnosticDeliveryState.PENDING, db.uploadDiagnosticDao().get(row.id)!!.deliveryState)
                assertEquals(0, uploader.execute())
                assertEquals(DiagnosticDeliveryState.DELIVERED, db.uploadDiagnosticDao().get(row.id)!!.deliveryState)
            }
        }
    }

    @Test fun noncanonicalConfiguredDestinationNeverReceivesDiagnostics() = onPersistenceWorker {
        rows(1)
        db.uploadServerDao().update(server.copy(url = server.url + "/"))
        EnrollmentTestStores.installApi(studyApi { _, _ -> error("Rejected destination received diagnostics") }).use {
            assertEquals(0, UploadDiagnosticsUploader(context, db).execute())
        }
        assertTrue(EnrollmentTestStores.apiRequests.isEmpty())
    }

    @Test fun exactEnrollmentOwnsRoutingCredentialsAndTheReceiptSettlesEachRow() = onPersistenceWorker {
        val rows = rows(2)
        val calls = mutableListOf<Map<*, *>>()
        EnrollmentTestStores.installApi(studyApi { name, args ->
            assertEquals("uploadAndroidUploadDiagnostics", name)
            assertEquals(UUID.fromString(server.studyId), args!![0])
            assertEquals(server.participantId, args[1])
            calls += args[2] as Map<*, *>
            UploadReceipt(setOf(UUID.fromString(rows.first().id)), setOf(UUID.fromString(rows.last().id)), 0)
        }).use { assertEquals(0, UploadDiagnosticsUploader(context, db).execute()) }
        EnrollmentTestStores.assertApiRequests(EnrollmentTestStores.ApiRequest(server.url), 1)
        assertEquals(CollectedUploadHeaders(server.sourceRandomDeviceId, server.apiKey).toMap(), calls.single())
        assertEquals(DiagnosticDeliveryState.DELIVERED, db.uploadDiagnosticDao().get(rows.first().id)!!.deliveryState)
        assertEquals(DiagnosticDeliveryState.DISCARDED, db.uploadDiagnosticDao().get(rows.last().id)!!.deliveryState)
        assertEquals(rows.size, db.uploadDiagnosticDao().forEnrollment(server.studyId, server.participantId, server.sourceRandomDeviceId,
            "${server.id}:${server.createdAt}").size)
    }

    @Test fun aReceiptThatDoesNotAccountForEveryRowSettlesNothing() = onPersistenceWorker {
        val rows = rows(2)
        assertEquals(rows.map { it.id }.toSet(), LocalUploadDiagnosticsStore.of(context).pending().map { it.id }.toSet())
        EnrollmentTestStores.installApi(studyApi { method, _ ->
            assertEquals("uploadAndroidUploadDiagnostics", method)
            UploadReceipt(setOf(UUID.fromString(rows.first().id), UUID.randomUUID()), emptySet(), 0)
        }).use { assertEquals(1, UploadDiagnosticsUploader(context, db).execute()) }
        EnrollmentTestStores.assertApiRequests(EnrollmentTestStores.ApiRequest(server.url), 1)
        assertTrue(rows.all { db.uploadDiagnosticDao().get(it.id)!!.deliveryState == DiagnosticDeliveryState.PENDING })
    }

    @Test fun existingHoldsReportOnlyScopedCountsOnceAndNeverSendPayloadOrRecordIdentity() = onPersistenceWorker {
        val secret = "held-content-sentinel"
        val rawId = UUID.randomUUID().toString()
        fun archive(reason: String, epoch: String, suffix: String) {
            val source = "$epoch:$rawId:$suffix"
            db.localDataQuarantineDao().insert(LocalDataQuarantineEntity(
                "dataQueue:$source", "dataQueue", source, server.studyId, server.participantId, server.sourceRandomDeviceId,
                secret.toByteArray(), reason, "2000-01-01T00:00:00Z",
            ))
        }
        val scope = "${server.id}:${server.createdAt}"
        archive(SERVER_DISCARDED_CAPTURE, scope, "v86-1")
        archive(SERVER_DISCARDED_CAPTURE, scope, "v86-2")
        archive("AMBIGUOUS_CAPTURE_CLOCK", scope, "disputed")
        archive(SERVER_DISCARDED_CAPTURE, "${server.id}:other-enrollment", "private-other")
        assertEquals(mapOf(AndroidCaptureHoldReason.ORIGINAL_AUTHORIZATION_MISSING.name to 2,
            "AMBIGUOUS_CAPTURE_CLOCK" to 1), PendingUploadCounter.heldCaptures(context))
        val submissions = mutableListOf<List<AndroidUploadDiagnosticEvent>>()
        var attempts = 0
        EnrollmentTestStores.installApi(studyApi { method, args ->
            assertEquals("uploadAndroidUploadDiagnostics", method)
            val body = args!![3] as CollectedUploadBody<*>
            assertTrue(secret !in body.json() && rawId !in body.json())
            val wire = decodedUploadBody<List<AndroidUploadDiagnosticEvent>>(body)
            submissions += wire
            if (++attempts == 1) throw java.io.IOException("synthetic response loss")
            UploadReceipt(wire.mapTo(linkedSetOf()) { UUID.fromString(it.id) }, emptySet(), 0)
        }).use {
            val uploader = UploadDiagnosticsUploader(context, db)
            assertEquals(1, uploader.execute())
            assertEquals(0, uploader.execute())
            assertEquals(0, uploader.execute())
        }
        assertEquals(2, attempts)
        assertEquals(submissions.first(), submissions.last())
        assertEquals(mapOf(AndroidCaptureHoldReason.ORIGINAL_AUTHORIZATION_MISSING to 2, null to 1),
            submissions.first().associate { it.captureHoldReason to it.count })
        assertTrue(submissions.first().all { it.issueCode == "SAMPLE_QUARANTINED" && it.firstOccurredAt.year > 2000 })
        assertEquals(4, db.localDataQuarantineDao().count("dataQueue"))
    }

    @Test fun olderHoldsStayLocalAfterARequiredConsentHaltEvenAfterResuming() = onPersistenceWorker {
        val source = "${server.id}:${server.createdAt}:synthetic-v86"
        val archive = LocalDataQuarantineEntity("dataQueue:$source", "dataQueue", source, server.studyId,
            server.participantId, server.sourceRandomDeviceId, byteArrayOf(7), SERVER_DISCARDED_CAPTURE, "2000-01-01T00:00:00Z")
        db.localDataQuarantineDao().insert(archive)
        val fence = ResearchErasureFence(context)
        fence.reconcileHaltSuspension(true, now = 1_000L, elapsed = 1_000L)
        fence.reconcileHaltSuspension(false, now = 2_000L, elapsed = 2_000L)
        EnrollmentTestStores.installApi(studyApi { _, _ -> error("A pre-stop hold was disclosed") }).use {
            assertEquals(0, UploadDiagnosticsUploader(context, db).execute())
        }
        assertTrue(EnrollmentTestStores.apiRequests.isEmpty())
        assertEquals(1, db.localDataQuarantineDao().count("dataQueue"))
    }

    /** At most 500 closed-code rows form one request well under the body budget, so a refusal keeps them all. */
    @Test fun badRequestKeepsEveryRowPendingWithoutRecursiveDiagnostics() = onPersistenceWorker {
        val rows = rows(4)
        var calls = 0
        EnrollmentTestStores.installApi(studyApi { name, args ->
            assertEquals("uploadAndroidUploadDiagnostics", name)
            calls++
            assertEquals(rows.size, decodedUploadBody<List<AndroidUploadDiagnosticEvent>>(args!![3]).size)
            throw httpFailure(HttpURLConnection.HTTP_BAD_REQUEST)
        }).use { assertEquals(1, UploadDiagnosticsUploader(context, db).execute()) }
        assertEquals(1, calls)
        assertTrue(rows.all { db.uploadDiagnosticDao().get(it.id)!!.deliveryState == DiagnosticDeliveryState.PENDING })
        assertEquals(rows.size, db.uploadDiagnosticDao().forEnrollment(server.studyId, server.participantId, server.sourceRandomDeviceId,
            "${server.id}:${server.createdAt}").size)
    }

    /** A merged span left by build 79 cannot be split at a pause; it stays in local quarantine and never blocks the batch. */
    @Test fun aLegacyMergedSpanIsQuarantinedAndTheRestUpload() = onPersistenceWorker {
        val point = rows(1).single()
        val span = point.copy(id = UUID.randomUUID().toString(), count = 2, sealedForUpload = true,
            lastOccurredAt = OffsetDateTime.parse(point.firstOccurredAt).plusMinutes(5).toString())
        db.uploadDiagnosticDao().upsert(span)
        var sent = emptyList<String>()
        EnrollmentTestStores.installApi(studyApi { _, args ->
            sent = decodedUploadBody<List<AndroidUploadDiagnosticEvent>>(args!![3]).map { it.id }
            UploadReceipt(setOf(UUID.fromString(point.id)), emptySet(), 0)
        }).use { assertEquals(0, UploadDiagnosticsUploader(context, db).execute()) }
        assertEquals(listOf(point.id), sent)
        assertEquals(DiagnosticDeliveryState.QUARANTINED, db.uploadDiagnosticDao().get(span.id)!!.deliveryState)
        assertTrue(db.localDataQuarantineDao().get("upload_diagnostics", span.id) != null)
    }

    /** The phone cannot see a pause the server applies; each occurrence keeps its own instant until the server filters it. */
    @Test fun occurrencesAreNeverMergedAcrossInstants() = onPersistenceWorker {
        val store = LocalUploadDiagnosticsStore.of(context)
        val beforePause = OffsetDateTime.parse("2026-10-20T14:00:00Z")
        val duringPause = beforePause.plusHours(2)
        store.recordFailure(LocalUploadModuleFamily.SENSOR, java.net.ConnectException(), occurredAt = beforePause)
        store.recordFailure(LocalUploadModuleFamily.SENSOR, java.net.ConnectException(), occurredAt = duringPause)

        val events = store.toWireEvents(store.pending())

        assertEquals(listOf(beforePause, duringPause), events.map { it.firstOccurredAt })
        assertTrue(events.all { it.count == 1 && it.firstOccurredAt.isEqual(it.lastOccurredAt) })
    }

    /**
     * Real call-adapter failures (400, 403, 500 and a refused connection, whose IOException arrives as a cause) carry
     * an API key, a collected app name and response text. None of them may reach the log (message or rendered
     * throwable), the persisted failure code, the stored diagnostic rows or the diagnostics upload body.
     */
    @Test fun failureSentinelsNeverReachLogsOrDiagnosticWireBytes() = onPersistenceWorker {
        val apiKey = "sentinelOne7c1"
        val collected = "collectedAppSentinel7c2"
        val responseText = "responseBodySentinel7c3"
        val sentinels = listOf(apiKey, collected, responseText)
        val event = ExtractedUsageEvent(eventType = fromInteractionType("Activity Resumed"), appPackageName = collected,
            interactionType = "Activity Resumed", timestamp = OffsetDateTime.parse("2026-10-30T12:00:00Z"),
            timezone = "America/Santiago", user = "", applicationLabel = collected, clientEventId = UUID.randomUUID())
        val body = CollectedUploadBody.encode(mapUsageSamplesForUpload(listOf(event)), ChronicleSample::class.java)!!
        val errors = MockWebServer().use { mock ->
            mock.enqueue(MockResponse().setResponseCode(400).setBody("""{"code":"VALIDATION_FAILED","message":"$responseText $apiKey"}"""))
            mock.enqueue(MockResponse().setResponseCode(403).setBody("$responseText $collected"))
            mock.enqueue(MockResponse().setResponseCode(500).setBody("<html>$responseText</html>"))
            val api = Utils.createRetrofitAdapter(mock.url("/").toString()).create(ChronicleStudyApi::class.java)
            fun fail() = checkNotNull(runCatching { api.uploadAndroidUsageEventData(UUID.fromString(server.studyId),
                server.participantId, CollectedUploadHeaders(server.sourceRandomDeviceId, apiKey).toMap(), body) }
                .exceptionOrNull() as? Exception) { "the upload must fail" }
            val refused = List(3) { fail() }
            mock.shutdown()
            refused + fail()
        }
        val codes = mutableListOf<String>()
        ShadowLog.clear()
        errors.forEach { error ->
            handleServerUploadFailure(context, "UploadWorker", error, LocalUploadModuleFamily.USAGE_LIFECYCLE, 0) { _, code ->
                codes += code
            }
        }
        val logged = ShadowLog.getLogs().joinToString("\n") { "${it.tag} ${it.msg} ${it.throwable?.stackTraceToString()}" }
        val stored = db.uploadDiagnosticDao().forEnrollment(server.studyId, server.participantId, server.sourceRandomDeviceId,
            "${server.id}:${server.createdAt}")
        assertEquals(listOf(400, 403, 500, null), stored.sortedBy { it.httpStatus ?: Int.MAX_VALUE }.map { it.httpStatus })
        assertTrue("closed failure codes only: $codes", codes.size == errors.size && codes.all { it.matches(Regex("[A-Z_]+")) })
        var wire = ""
        EnrollmentTestStores.installApi(studyApi { _, args ->
            wire = (args!![3] as CollectedUploadBody<*>).json()
            UploadReceipt(stored.mapTo(linkedSetOf()) { UUID.fromString(it.id) }, emptySet(), 0)
        }).use { assertEquals(0, UploadDiagnosticsUploader(context, db).execute()) }
        assertTrue("the diagnostics upload ran", wire.isNotEmpty())
        for (sentinel in sentinels) {
            assertTrue("$sentinel reached the log", sentinel !in logged)
            assertTrue("$sentinel reached a failure code", codes.none { sentinel in it })
            assertTrue("$sentinel reached a stored diagnostic", stored.none { sentinel in it.toString() })
            assertTrue("$sentinel reached the diagnostics wire bytes", sentinel !in wire)
        }
    }

    private fun rows(count: Int): List<UploadDiagnosticEntity> = List(count) {
        val occurredAt = OffsetDateTime.now().toString()
        UploadDiagnosticEntity(UUID.randomUUID().toString(), server.studyId, server.participantId, server.sourceRandomDeviceId,
            "${server.id}:${server.createdAt}", LocalDate.now().toString(), LocalUploadModuleFamily.SENSOR.name,
            UploadFailureIssue.CONNECTION_FAILURE.name, 1, occurredAt, occurredAt, null, null)
    }.also { it.forEach(db.uploadDiagnosticDao()::upsert) }

    private fun httpFailure(status: Int) = HttpException(Response.error<Any>(status, "synthetic rejection".toResponseBody()))
}
