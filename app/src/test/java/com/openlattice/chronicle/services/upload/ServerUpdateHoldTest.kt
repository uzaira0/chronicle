package com.openlattice.chronicle.services.upload

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.R
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.enrollmentRequestFailureMessage
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.olderServerEnrollmentMessage
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.android.fromInteractionType
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.audit.auditWorkerParameters
import com.openlattice.chronicle.audit.studyApi
import com.openlattice.chronicle.collection.CollectionUploadEvidence
import com.openlattice.chronicle.collection.state.BackgroundPersistenceRule
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.data.MobileParticipationStatus
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.ChronicleCallException
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.sync.CHRONICLE_SYNC_IMMEDIATE_WORK_NAME
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.ui.DashboardDataRepository
import com.openlattice.chronicle.ui.renderServerUpdateNote
import java.net.HttpURLConnection
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Collections
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A study server older than this app, or one that refuses a whole upload request, loses nothing: the rows stay queued,
 * the participant reads why and that nothing is asked of them, and uploads resume by themselves once the server names a
 * release this build works with or accepts the data type again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ServerUpdateHoldTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    @get:Rule val persistence = BackgroundPersistenceRule()
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val calls = Collections.synchronizedList(mutableListOf<String>())
    private var statusFailure: Exception? = null
    private var usageFailure: Exception? = null
    // The release the status reply names, as the client's interceptor would observe it.
    private var statusRelease: String? = null
    private lateinit var serverUrl: String

    @Before fun enroll() {
        AuditStores.install(context, enrolled = true)
        onPersistenceWorker { ResearchPersistenceGate.initialize(context) }
        serverUrl = server().url
        EnrollmentTestStores.api = studyApi { method, args ->
            calls += method
            when (method) {
                "getDeviceParticipationStatus" -> statusFailure?.let { throw it }
                    ?: MobileParticipationStatus(ParticipationStatus.ENROLLED, OffsetDateTime.now(ZoneOffset.UTC), emptyList())
                        .also { statusRelease?.let { ServerRelease.observe(serverUrl, it) } }
                "uploadAndroidUsageEventData" -> usageFailure?.let { throw it } ?: UploadReceipt(
                    decodedUploadBody<List<Map<String, Any?>>>(args!![3]).mapTo(linkedSetOf()) {
                        UUID.fromString(it.getValue("clientEventId") as String)
                    }, emptySet(), ((args[2] as Map<*, *>)[CollectionUploadEvidence.SETTINGS_VERSION_HEADER] as String).toInt())
                "uploadAndroidUploadDiagnostics" -> UploadReceipt(
                    decodedUploadBody<List<Map<String, Any?>>>(args!![3]).mapTo(linkedSetOf()) {
                        UUID.fromString(it.getValue("id") as String)
                    }, emptySet(), 0)
                else -> error("unexpected API $method")
            }
        }
        db().queueEntryData().insertEntry(QueueEntry(1_000, 1, JsonSerializer.serializeQueueEntry(listOf(ExtractedUsageEvent(
            eventType = fromInteractionType("Activity Resumed"), appPackageName = "cl.banco.app",
            interactionType = "Activity Resumed", timestamp = OffsetDateTime.parse("2026-10-30T09:15:00-03:00"),
            timezone = "America/Santiago", user = "Study participant", applicationLabel = "Banco",
            clientEventId = UUID.randomUUID(), usageIdentityVersion = 2, uncertainReread = false,
        )))))
    }

    @After fun close() {
        onPersistenceWorker { ServerRelease.clear(context) }
        UploadQueueSingleFlight.release(COMBINED_UPLOAD_WORK_NAME)
        EnrollmentTestStores.db?.close()
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
        EnrollmentTestStores.api = null
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
    }

    private fun db() = ChronicleDb.getInstance(context)
    private fun server() = onPersistenceWorker { db().uploadServerDao().getConfiguredServer()!! }
    private fun queuedUsage() = onPersistenceWorker { db().queueEntryData().getSize() }
    private fun note() = onPersistenceWorker { ServerRelease.note(context, server()) }
    private fun health() = onPersistenceWorker { DashboardDataRepository.loadServerHealth(context, listOf(server()), online = true).message }
    private fun worker() = onPersistenceWorker { CombinedUploadWorker(context, auditWorkerParameters()).doWork() }
    private fun serverNames(release: String) = ServerRelease.observe(server().url, release)
    private fun immediateRuns() = androidx.work.WorkManager.getInstance(context)
        .getWorkInfosForUniqueWork(CHRONICLE_SYNC_IMMEDIATE_WORK_NAME).get()
    private fun refusal(code: String?) = ChronicleCallException("POST", "request",
        code?.let { """{"code":"$it","message":"refused"}""" } ?: "", HttpURLConnection.HTTP_BAD_REQUEST)

    @Test fun anOlderServerHoldsEveryUploadKeepsTheRowsAndCountsNoFailure() {
        serverNames("2026.1.1")
        repeat(2) {
            assertEquals(ListenableWorker.Result.success(), worker())
            assertEquals("only the status step runs while the server is older", listOf("getDeviceParticipationStatus"), calls.distinct())
            assertEquals(1, queuedUsage())
        }
        assertEquals(0, server().consecutiveFailures)
        assertEquals(0, server().usageUploadFailureCount)
        assertTrue(LocalUploadDiagnosticsStore.of(context).pending().isEmpty())
        assertEquals(ServerUpdateNote(older = true, release = "2026.1.1"), note())
        assertEquals(context.getString(R.string.server_health_server_older), health())

        // The study team updates the server: the next status step reads the new release and the rows go.
        serverNames("2099.1.1")
        assertEquals(ListenableWorker.Result.success(), worker())
        assertTrue("uploadAndroidUsageEventData" in calls)
        assertEquals(0, queuedUsage())
        assertNull(note())
        assertEquals(context.getString(R.string.server_health_healthy), health())
    }

    @Test fun theFirstReplyNamingANewEnoughReleaseEndsTheHoldWhateverTheRequest() {
        serverNames("2026.1.1")
        worker()
        assertEquals(true, note()?.older)
        val heard = ServerRelease.changes.value
        // Any answer from the enrolled server, a sensor-availability post for one, passes ServerRelease.observe.
        serverNames("2099.1.1")
        assertTrue("the Uploads screen is told the release changed", ServerRelease.changes.value != heard)
        assertNull("the hold ends without waiting for the next upload run", note())
        assertTrue(health() != context.getString(R.string.server_health_server_older))
        assertEquals(1, queuedUsage())
    }

    @Test fun aReplyNamingNoReleaseOrAnUnreadableOneDoesNotEndTheHold() {
        serverNames("2026.12.12")
        worker()
        ServerRelease.resetMemory()
        for (release in listOf(null, "main-snapshot")) {
            statusRelease = release
            assertEquals(ListenableWorker.Result.success(), worker())
            assertEquals(listOf("getDeviceParticipationStatus"), calls.distinct())
            assertEquals(1, queuedUsage())
            assertEquals(true, note()?.older)
        }

        statusRelease = ServerRelease.FLOOR
        assertEquals(ListenableWorker.Result.success(), worker())
        assertEquals(1, calls.count { it == "uploadAndroidUsageEventData" })
        assertEquals(0, queuedUsage())
        assertNull(note())
    }

    @Test fun unreadableVersionAfterAnOldReleaseCannotRestartTheUploadWorker() {
        statusRelease = "2026.12.12"
        worker()
        statusRelease = "main-snapshot"
        worker()
        assertEquals(listOf("getDeviceParticipationStatus"), calls.distinct())
        assertEquals(1, queuedUsage())
        assertEquals("2026.12.12", note()?.release)
    }

    @Test fun uploadNowWhileHeldAsksTheServerAndStartsTheRunOnlyWhenItIsNewEnough() {
        serverNames("2026.1.1")
        worker()
        calls.clear()
        statusRelease = "2026.1.1"
        assertTrue("still held", onPersistenceWorker { uploadNowWhileHeld(context) })
        assertEquals("one small request that carries the header", listOf("getDeviceParticipationStatus"), calls.toList())
        assertEquals(true, note()?.older)
        assertEquals(1, queuedUsage())
        assertTrue(immediateRuns().isEmpty())

        statusRelease = "2099.1.1"
        assertFalse("the hold ended", onPersistenceWorker { uploadNowWhileHeld(context) })
        assertNull(note())
        assertFalse("the upload run was started", immediateRuns().isEmpty())
    }

    @Test fun uploadNowWhileHeldKeepsTheHoldWhenTheServerCannotBeReached() {
        serverNames("2026.1.1")
        worker()
        statusFailure = java.io.IOException("offline")
        assertTrue(onPersistenceWorker { uploadNowWhileHeld(context) })
        assertEquals(true, note()?.older)
        assertTrue(immediateRuns().isEmpty())
    }

    @Test fun aServerThatNamesNoReleaseOrOneThatDoesNotParseIsNeverHeld() {
        assertEquals(ListenableWorker.Result.success(), worker())
        assertEquals(0, queuedUsage())
        assertNull(note())

        db().queueEntryData().insertEntry(QueueEntry(2_000, 2, JsonSerializer.serializeQueueEntry(emptyList())))
        serverNames("main-snapshot")
        assertEquals(ListenableWorker.Result.success(), worker())
        assertNull(note())
    }

    @Test fun aStatusStepRefusedAsServerUpdateRequiredHoldsWithoutCountingAFailure() {
        serverNames("2026.1.1")
        statusFailure = refusal(ServerRelease.SERVER_UPDATE_REQUIRED_CODE)
        repeat(3) { assertEquals(ListenableWorker.Result.success(), worker()) }
        assertEquals(listOf("getDeviceParticipationStatus"), calls.distinct())
        assertEquals(1, queuedUsage())
        assertEquals(0, server().consecutiveFailures)
        assertTrue(LocalUploadDiagnosticsStore.of(context).pending().isEmpty())
        val note = checkNotNull(note())
        assertTrue(note.older)
        assertEquals("2026.1.1", note.release)
        assertEquals(ServerRelease.SERVER_UPDATE_REQUIRED_CODE, note.code)
        assertEquals(HttpURLConnection.HTTP_BAD_REQUEST, note.httpStatus)
        assertEquals(context.getString(R.string.server_health_server_older), health())

        statusFailure = null
        serverNames("2099.1.1")
        assertEquals(ListenableWorker.Result.success(), worker())
        assertEquals(0, queuedUsage())
        assertNull(note())
    }

    @Test fun aPreviousCompatibleReplyCannotClearALaterUpdateRefusalOrForgetOtherRefusals() {
        serverNames(ServerRelease.FLOOR)
        usageFailure = refusal("BAD_REQUEST")
        worker()
        usageFailure = null
        statusFailure = refusal(ServerRelease.SERVER_UPDATE_REQUIRED_CODE)
        worker()
        assertEquals(true, note()?.older)
        assertEquals(setOf(LocalUploadModuleFamily.USAGE_LIFECYCLE.name), note()?.families)
        assertTrue(onPersistenceWorker { uploadNowWhileHeld(context) })
        assertTrue(immediateRuns().isEmpty())
        statusFailure = null
        assertFalse(onPersistenceWorker { uploadNowWhileHeld(context) })
        assertEquals(1, queuedUsage())
        assertEquals(false, note()?.older)
        worker()
        assertNull(note())
        assertEquals(0, queuedUsage())
    }

    @Test fun anotherRefusedStatusStepStillCountsAsAFailedUpload() {
        statusFailure = refusal(null)
        assertEquals(ListenableWorker.Result.retry(), worker())
        assertEquals(1, server().consecutiveFailures)
        assertNull(note())
    }

    @Test fun aWholeRequestTheServerRefusesIsNotedForItsDataTypeAndClearedByTheNextAcceptedUpload() {
        serverNames("2099.1.1")
        usageFailure = refusal("BAD_REQUEST")
        worker()
        assertEquals(1, queuedUsage())
        val note = checkNotNull(note())
        assertFalse(note.older)
        assertEquals(setOf(LocalUploadModuleFamily.USAGE_LIFECYCLE.name), note.families)
        assertEquals("BAD_REQUEST", note.code)
        assertEquals(HttpURLConnection.HTTP_BAD_REQUEST, note.httpStatus)
        assertEquals("2099.1.1", note.release)
        assertEquals(context.getString(R.string.server_health_server_refused), health())
        // The same failure is in the diagnostics the study receives, under the code they already carry.
        assertTrue(LocalUploadDiagnosticsStore.of(context).recent().any {
            it.issue == UploadFailureIssue.HTTP_CLIENT_ERROR.name && it.httpStatus == HttpURLConnection.HTTP_BAD_REQUEST
        })
        val lines = renderServerUpdateNote(note) { id, args -> context.getString(id, *args) }
        assertTrue(lines, "BAD_REQUEST" in lines && "400" in lines && "2099.1.1" in lines)

        usageFailure = null
        worker()
        assertEquals(0, queuedUsage())
        assertNull(note())
    }

    @Test fun aRowLevelRefusalIsNotARequestRefusal() {
        usageFailure = refusal(UploadLimits.UPLOAD_ROW_REJECTED_CODE)
        worker()
        assertNull(note())
    }

    @Test fun enrollingOnAnOlderServerEndsWithTheStudyTeamMessage() {
        val url = "https://older.example.org"
        assertNull(olderServerEnrollmentMessage(url))
        ServerRelease.observe(url, "2026.1.1")
        assertEquals(R.string.enrollment_server_older, olderServerEnrollmentMessage(url))
        ServerRelease.observe(url, "2099.1.1")
        assertNull(olderServerEnrollmentMessage(url))
        assertEquals(R.string.enrollment_server_older,
            enrollmentRequestFailureMessage(refusal(ServerRelease.SERVER_UPDATE_REQUIRED_CODE)))
        assertEquals(R.string.enrollment_server_incompatible, enrollmentRequestFailureMessage(refusal(null)))
    }

    @Test fun everyRequestNamesThisBuildAndTheOldestServerReleaseItWorksWith() {
        val sent = ServerRelease.announce(okhttp3.Request.Builder().url("https://study.example.org/chronicle/v4/x").build())
        assertEquals("android/${BuildConfig.VERSION_CODE}", sent.header("X-Chronicle-App-Build"))
        assertEquals(ServerRelease.FLOOR, sent.header("X-Chronicle-Min-Server-Release"))
        assertTrue(ServerReleaseName.parse(ServerRelease.FLOOR) != null)
    }

    @Test fun theNoteBelongsToItsEnrollmentAndWithdrawalForgetsIt() {
        serverNames("2026.1.1")
        worker()
        assertEquals(true, note()?.older)
        onPersistenceWorker { ServerRelease.clear(context) }
        assertNull(note())
        assertNull(ServerRelease.lastSeen(server().url))
    }
}
