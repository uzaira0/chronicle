package com.openlattice.chronicle.ui

import org.junit.Assert.assertNull
import androidx.core.view.ViewCompat
import com.openlattice.chronicle.audit.studyApi
import com.openlattice.chronicle.services.upload.ServerRelease
import androidx.core.view.isVisible
import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.core.view.descendants
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.R
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.StorageAdmission
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.services.upload.LOCAL_STORAGE_RESERVE_BYTES
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadDiagnosticsPersistence
import com.openlattice.chronicle.services.upload.LocalUploadDiagnosticsStore
import com.openlattice.chronicle.services.upload.LocalUploadIssueBucket
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.insertOwnedDay
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** What the participant's dashboard says about collection and uploads on an enrolled pilot phone. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class DashboardStatusTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Before fun enroll() {
        AuditStores.install(context, enrolled = true)
        onPersistenceWorker { ResearchPersistenceGate.initialize(context) }
    }

    @After fun close() {
        StorageAdmission.clear(context)
        EnrollmentTestStores.db?.close()
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
        onPersistenceWorker { ResearchPersistenceGate.resetAfterLocalStoreRecovery() }
    }

    private fun snapshot() = onPersistenceWorker { runBlocking { DashboardDataRepository.load(context) } }

    @Test fun overviewCardsBindWhileThePrivacyWriterHasItsLease() = withPrivacyWriter {
        assertBinds(OverviewFragment(), R.id.overviewStudyId, R.id.overviewParticipantId,
            R.id.overviewLastUpload, R.id.overviewLatestTimestamp, R.id.overviewCollectionStatus, R.id.overviewServerHealth)
    }

    @Test fun overviewShowsAndClearsTheHoldWhileOpenEvenWithNotificationsBlocked() {
        shadowOf(context).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val server = onPersistenceWorker { ChronicleDb.getInstance(context).uploadServerDao().getConfiguredServer()!! }
        val warning = context.getString(R.string.server_health_server_older)
        val fragment = OverviewFragment()
        try {
            withHostedFragment(fragment) {
                fun message() = fragment.requireView().findViewById<TextView>(R.id.overviewServerHealth)?.text
                awaitDashboardUi { message() != null }
                onPersistenceWorker {
                    ServerRelease.observe(server.url, "2026.1.1")
                    assertTrue(ServerRelease.holdsUploads(context, server))
                }
                awaitDashboardUi { message() == warning }
                ServerRelease.observe(server.url, ServerRelease.FLOOR)
                awaitDashboardUi { message() != null && message() != warning }
            }
        } finally {
            onPersistenceWorker { ServerRelease.clear(context) }
        }
    }

    @Test fun uploadCardsBindWhileThePrivacyWriterHasItsLease() = withPrivacyWriter {
        assertBinds(UploadsFragment(), R.id.uploadsRemaining) {
            it.containsUploadHeading(R.id.uploadsAtAGlance, R.string.last_upload_header) &&
                it.containsUploadHeading(R.id.uploadsToday, R.string.uploads_today) &&
                it.containsUploadHeading(R.id.uploadsHistory, R.string.daily_label)
        }
    }

    private fun View.containsUploadHeading(container: Int, title: Int) =
        findViewById<ViewGroup>(container).descendants.filterIsInstance<TextView>().any { it.text == context.getString(title) }

    @Test fun dataSharingBindsWhileThePrivacyWriterHasItsLease() = withPrivacyWriter {
        assertBinds(DataSharingFragment(), R.id.sensorsSummary) { view ->
            view.findViewById<ViewGroup>(R.id.appUsageModuleList).childCount > 0
        }
    }

    @Test fun settingsBindWhileThePrivacyWriterHasItsLease() = withPrivacyWriter {
        assertBinds(SettingsHomeFragment(), R.id.settingsServerSummary)
    }

    @Test fun uploadHistoryReadsRoomWhileDiagnosticsWriterHasItsMonitor() {
        val store = onPersistenceWorker {
            LocalUploadDiagnosticsStore.of(context).apply {
                repeat(2) { recordOperational(LocalUploadModuleFamily.USAGE_LIFECYCLE, LocalOperationalIssue.LOCAL_WRITE_FAILED) }
            }
        }
        withWriter({ entered, release ->
            LocalUploadDiagnosticsStore(object : LocalUploadDiagnosticsPersistence {
                override fun load(): List<LocalUploadIssueBucket> = emptyList()

                override fun save(buckets: List<LocalUploadIssueBucket>) {
                    entered.countDown()
                    release.await()
                }
            }).clear()
        }) {
            assertBinds(UploadsFragment()) { it.containsUploadHeading(R.id.uploadsHistory, R.string.daily_label) }
            val read = FutureTask { store.recent() }
            thread(isDaemon = true) { read.run() }
            assertEquals(2, read.get(2, TimeUnit.SECONDS).single().count)
        }
    }

    @Test fun deadlineRendersWhileTheBlockingReadIsStillWaiting() {
        val monitor = Any()
        val rendered = CountDownLatch(1)
        val result = FutureTask {
            runBlocking {
                readDashboardCard({ synchronized(monitor) { "late result" } }) {
                    assertEquals(null, it)
                    rendered.countDown()
                }
            }
        }
        synchronized(monitor) {
            thread(isDaemon = true) { result.run() }
            assertTrue("The reader blocked the deadline callback", rendered.await(3, TimeUnit.SECONDS))
            assertFalse(result.isDone)
        }
        result.get(2, TimeUnit.SECONDS)
    }

    private fun assertBinds(fragment: Fragment, vararg fields: Int, extra: (View) -> Boolean = { true }) {
        val pending = listOf(R.string.dashboard_reading_local_data, R.string.dashboard_study_unavailable,
            R.string.dashboard_uploads_unavailable, R.string.dashboard_upload_summary_unavailable,
            R.string.collection_status_unavailable, R.string.dashboard_server_unavailable,
            R.string.dashboard_upload_history_unavailable, R.string.dashboard_sensors_unavailable)
            .map(context::getString)
        withHostedFragment(fragment) {
            val start = System.nanoTime()
            val view = fragment.requireView()
            awaitDashboardUi {
                fields.all { id ->
                    val field = view.findViewById<TextView>(id) ?: return@all false
                    field.visibility == View.GONE || field.text.isNotBlank() && pending.none { it in field.text }
                } && extra(view)
            }
            assertTrue("Dashboard took more than two seconds to bind",
                System.nanoTime() - start <= TimeUnit.SECONDS.toNanos(2))
        }
    }

    private fun withPrivacyWriter(check: () -> Unit) = withWriter({ entered, release ->
        ResearchPersistenceGate.stop {
            entered.countDown()
            release.await()
        }
    }, check)

    private fun withWriter(hold: (CountDownLatch, CountDownLatch) -> Unit, check: () -> Unit) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = thread(isDaemon = true) { hold(entered, release) }
        try {
            assertTrue("Writer never acquired its lease", entered.await(5, TimeUnit.SECONDS))
            check()
        } finally {
            release.countDown()
            writer.join(5_000)
        }
    }

    /** The phone runs low on storage: the dashboard says collection is paused for storage, and stops once space returns. */
    @Test fun lowStorageShowsCollectionPausedUntilSpaceReturns() {
        val paused = context.getString(R.string.collection_paused_storage)

        onPersistenceWorker { StorageAdmission.allowed(context, LOCAL_STORAGE_RESERVE_BYTES - 1) }
        assertEquals(paused, snapshot().collection.message)

        onPersistenceWorker { StorageAdmission.allowed(context, LOCAL_STORAGE_RESERVE_BYTES) }
        assertNotEquals(paused, snapshot().collection.message)
    }

    /**
     * The participant taps Upload now: the upload is queued and confirmed, the button rests so repeated taps do not
     * stack uploads, and comes back after five seconds; Details opens and closes the upload history.
     */
    @Test fun uploadNowQueuesOneUploadAndRestsTheButton() {
        val fragment = UploadsFragment()
        withHostedFragment(fragment) {
            val view = fragment.requireView()
            val details = view.findViewById<View>(R.id.uploadsDetails)
            val shown = details.visibility
            view.findViewById<View>(R.id.uploadsDetailsButton).performClick()
            assertNotEquals(shown, details.visibility)
            view.findViewById<View>(R.id.uploadsDetailsButton).performClick()
            assertEquals(shown, details.visibility)

            val button = view.findViewById<View>(R.id.uploadNowButton)
            button.performClick()
            assertFalse(button.isEnabled)
            awaitDashboardUi { ShadowToast.getTextOfLatestToast() == context.getString(R.string.upload_queued) }
            assertFalse(button.isEnabled)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
            assertTrue(button.isEnabled)
        }
    }

    /**
     * A participant who opens Uploads because data is not leaving reads why under Remaining to Upload, in the Overview
     * card's words. Upload Now then asks the server again instead of starting a run that would send nothing, and the
     * sentence goes as soon as a reply names a release this build works with.
     */
    @Test fun uploadsSaysWhyRowsWaitAndUploadNowChecksTheServerAgain() {
        onPersistenceWorker {
            val server = ChronicleDb.getInstance(context).uploadServerDao().getConfiguredServer()!!
            ServerRelease.observe(server.url, "2026.1.1")
            assertTrue(ServerRelease.holdsUploads(context, server))
        }
        val sentence = context.getString(R.string.server_health_server_older)
        val fragment = UploadsFragment()
        // The status check Upload Now sends cannot reach the server.
        val offline = EnrollmentTestStores.installApi(studyApi { _, _ ->
            throw java.io.IOException("offline")
        })
        try {
            withHostedFragment(fragment) {
                val view = fragment.requireView()
                val hold = view.findViewById<TextView>(R.id.uploadsServerHold)
                awaitDashboardUi { hold.isVisible && hold.text == sentence }
                val button = view.findViewById<View>(R.id.uploadNowButton)
                // While held, Upload Now asks the server again; the sentence above it is why rows wait.
                assertTrue(button.isEnabled)
                assertEquals(sentence, ViewCompat.getStateDescription(button))
                // A resting button (only while that check is in flight) must look resting.
                val primary = button as com.google.android.material.button.MaterialButton
                val enabled = intArrayOf(android.R.attr.state_enabled)
                val disabled = intArrayOf(-android.R.attr.state_enabled)
                assertNotEquals(primary.backgroundTintList!!.getColorForState(enabled, 0),
                    primary.backgroundTintList!!.getColorForState(disabled, 0))
                assertNotEquals(primary.textColors.getColorForState(enabled, 0), primary.textColors.getColorForState(disabled, 0))
                // The server cannot be reached here, so the check keeps the hold: no run, the sentence stays.
                button.performClick()
                assertFalse("the button rests while the check is in flight", button.isEnabled)
                awaitDashboardUi { button.isEnabled }
                assertNull("Upload Now started a run while held", ShadowToast.getTextOfLatestToast())
                assertTrue(hold.isVisible && hold.text == sentence)

                // A reply that names a new enough release, to any request, ends the hold on screen.
                val server = onPersistenceWorker { ChronicleDb.getInstance(context).uploadServerDao().getConfiguredServer()!! }
                ServerRelease.observe(server.url, "2099.1.1")
                awaitDashboardUi { !hold.isVisible }
                assertNull(ViewCompat.getStateDescription(button))
                assertTrue(button.isEnabled)
            }
        } finally {
            offline.close()
            onPersistenceWorker { ServerRelease.clear(context) }
        }
    }

    @Test fun uploadsSaysNothingAboutTheServerWhenUploadsAreNotHeld() {
        val fragment = UploadsFragment()
        withHostedFragment(fragment) {
            val view = fragment.requireView()
            awaitDashboardUi { view.findViewById<View>(R.id.uploadsRemainingLabel).isVisible }
            assertFalse(view.findViewById<View>(R.id.uploadsServerHold).isVisible)
        }
    }

    /** The Uploads history shows what this phone sent and failed to send today. */
    @Test fun uploadHistoryShowsTodaysCounts() {
        val today = LocalDate.now().toString()
        onPersistenceWorker {
            val db = ChronicleDb.getInstance(context)
            val server = db.uploadServerDao().getConfiguredServer()!!
            db.uploadStatsDao().insertOwnedDay(server, today)
            db.uploadStatsDao().incrementUsageCount(server.id, today, 3)
            db.uploadStatsDao().incrementBatteryCount(server.id, today, 1)
            db.uploadStatsDao().incrementUsageFailureCount(server.id, today, 2)
        }

        val day = snapshot().servers.single().history.single()
        assertEquals(today, day.date)
        assertEquals(3, day.counts.succeededToday.usageAndLifecycle)
        assertEquals(1, day.counts.succeededToday.batterySamples)
        assertEquals(2, day.counts.failedToday.usageAttempts)
        assertEquals(0, day.counts.failedToday.batteryAttempts)
    }
}
