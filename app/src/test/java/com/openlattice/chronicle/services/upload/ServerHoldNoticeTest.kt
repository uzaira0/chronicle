package com.openlattice.chronicle.services.upload

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.MainActivity
import com.openlattice.chronicle.R
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.state.BackgroundPersistenceRule
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.services.notifications.notificationContext
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.ui.DashboardDataRepository
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class ServerHoldNoticeTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    @get:Rule val persistence = BackgroundPersistenceRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private lateinit var owner: UploadServerEntity

    @Before fun enroll() {
        AuditStores.install(app, enrolled = true)
        ResearchPersistenceGate.initialize(app)
        owner = checkNotNull(ChronicleDb.getInstance(app).uploadServerDao().getConfiguredServer())
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After fun close() {
        ServerRelease.clear(app)
        EnrollmentTestStores.db?.close()
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
    }

    private fun posted() = shadowOf(manager).getNotification(ServerHoldNotice.ID)

    @Test fun blockedHoldRetriesOnceAndOpensUploadsWithoutIdentifyingTheStudy() {
        ServerRelease.observe(owner.url, "2026.1.1")
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(ServerRelease.holdsUploads(app, owner))
        assertNull(posted())
        assertEquals(true, ServerRelease.note(app, owner)?.older)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(ServerRelease.holdsUploads(app, owner))
        val notice = checkNotNull(posted())
        assertEquals(Notification.VISIBILITY_SECRET, notice.visibility)
        assertEquals(app.notificationContext().getString(R.string.server_hold_notice),
            notice.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        val intent = shadowOf(notice.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertEquals(R.id.nav_uploads, intent.getIntExtra(MainActivity.EXTRA_SELECT_TAB, 0))

        manager.cancel(ServerHoldNotice.ID)
        ShadowSystemClock.advanceBy(Duration.ofDays(2))
        ServerRelease.resetMemory()
        assertTrue(ServerRelease.holdsUploads(app, owner))
        assertNull("Dismissing a notice keeps this episode quiet", posted())
        ServerRelease.observe(owner.url, ServerRelease.FLOOR)
        assertNull(ServerRelease.note(app, owner))
        ServerRelease.observe(owner.url, "2026.1.1")
        assertTrue(ServerRelease.holdsUploads(app, owner))
        assertNotNull(posted())
        ServerRelease.observe(owner.url, ServerRelease.FLOOR)
        assertNull(ServerRelease.note(app, owner))
        assertNull(posted())
    }

    @Test @Config(qualifiers = "es-rCL")
    fun spanishNoticeAndOfflineOverviewSurviveRestartAndRecoverTogether() {
        ServerRelease.observe(owner.url, "2026.12.12")
        assertTrue(ServerRelease.holdsUploads(app, owner))
        val text = checkNotNull(posted()).extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertTrue(text, text.contains("Abra Envíos"))
        ServerRelease.resetMemory()
        assertTrue(ServerRelease.holdsUploads(app, owner))
        val offline = DashboardDataRepository.loadServerHealth(app, listOf(owner), online = false)
        assertTrue(offline.message, offline.message.contains("actualizar el servidor"))
        ServerRelease.observe(owner.url, ServerRelease.FLOOR)
        assertNull(ServerRelease.note(app, owner))
        assertNull(posted())
        ShadowSystemClock.advanceBy(Duration.ofDays(1))
        ServerRelease.uploadRefused(app, owner, UploadQueueTable.NOTIFICATIONS, null, 400)
        ServerRelease.uploadAccepted(app, owner, UploadQueueTable.NOTIFICATION_ACTIVITY)
        assertNotNull(posted())
        ServerRelease.uploadAccepted(app, owner, UploadQueueTable.NOTIFICATIONS)
        assertNull(posted())
    }

    @Test fun repeatedRecoveriesAcrossQueuesAndRestartsStillAllowOnlyOneAlertPerDay() {
        val usage = UploadQueueTable.USAGE
        ServerRelease.uploadRefused(app, owner, usage, "BAD_REQUEST", 400)
        assertNotNull(posted())
        ServerRelease.uploadAccepted(app, owner, usage)
        repeat(95) {
            ShadowSystemClock.advanceBy(Duration.ofMinutes(15))
            ServerRelease.resetMemory()
            ServerRelease.uploadRefused(app, owner, UploadQueueTable.BATTERY, null, 400)
            assertNotNull(ServerRelease.note(app, owner))
            assertNull("Recovery must not rearm alerts every sync", posted())
            ServerRelease.uploadAccepted(app, owner, UploadQueueTable.BATTERY)
        }
        ShadowSystemClock.advanceBy(Duration.ofMinutes(15))
        ServerRelease.uploadRefused(app, owner, usage, null, 400)
        assertNotNull(posted())
    }

    @Test fun acceptedSystemEventsCannotDismissOrRearmAUsageRefusal() {
        val usage = UploadQueueTable.USAGE
        ServerRelease.uploadRefused(app, owner, usage, "BAD_REQUEST", 400)
        assertNotNull(posted())
        ServerRelease.resetMemory()
        ServerRelease.uploadAccepted(app, owner, UploadQueueTable.SYSTEM_EVENTS)
        assertNotNull(posted())
        manager.cancel(ServerHoldNotice.ID)
        ServerRelease.uploadAccepted(app, owner, UploadQueueTable.IN_APP_SECTIONS)
        ServerRelease.uploadRefused(app, owner, usage, "BAD_REQUEST", 400)
        assertNull("No second alert for the same blocked queue", posted())
        assertNotNull(ServerRelease.note(app, owner))
        ServerRelease.uploadAccepted(app, owner, usage)
        assertNull(ServerRelease.note(app, owner))
    }

    @Test fun refusalLastsUntilAllAffectedFamiliesRecoverOrEnrollmentIsErased() {
        val usage = UploadQueueTable.USAGE
        val battery = UploadQueueTable.BATTERY
        ServerRelease.uploadRefused(app, owner, usage, "BAD_REQUEST", 400)
        assertNotNull(posted())
        ServerRelease.uploadRefused(app, owner, battery, null, 400)
        ServerRelease.uploadAccepted(app, owner, usage)
        assertNotNull(posted())
        ServerHoldNotice.sync(app, owner.copy(participantId = "previous"), null)
        assertNotNull("A different enrollment cannot clear this notice", posted())
        ServerRelease.uploadAccepted(app, owner, battery)
        assertNull(posted())
        ShadowSystemClock.advanceBy(Duration.ofDays(1))
        ServerRelease.uploadRefused(app, owner, usage, null, 400)
        assertNotNull(posted())
        ServerRelease.clear(app)
        assertNull(posted())
        ServerRelease.uploadRefused(app, owner, usage, null, 400)
        assertNotNull("Erasing an enrollment also erases its alert limit", posted())
    }
}
