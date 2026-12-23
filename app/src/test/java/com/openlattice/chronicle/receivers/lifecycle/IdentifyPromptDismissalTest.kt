package com.openlattice.chronicle.receivers.lifecycle

import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.identification.DeviceUser
import com.openlattice.chronicle.collection.identification.SharedDeviceUseSpans
import com.openlattice.chronicle.collection.identification.TargetUserRouter
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.services.notifications.IDENTIFY_USER_CHANNEL_ID
import com.openlattice.chronicle.services.notifications.NOTIFICATION_DELETED_ACTION
import com.openlattice.chronicle.services.notifications.SharedDevicePromptOutcomes
import com.openlattice.chronicle.services.upload.LocalUploadDiagnosticsStore
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.ui.awaitDashboardUi
import com.openlattice.chronicle.utils.Utils
import com.openlattice.chronicle.utils.registerPrivateReceiver
import com.openlattice.chronicle.utils.registerSystemBroadcastReceiver
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Pilot path 8 on a shared phone: swiping away the "who is using this device" prompt means nobody answered, so the
 * device user goes back to Not set and later usage is not attributed to whoever answered last.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], shadows = [EnrollmentTestStores.LifecycleModules::class])
class IdentifyPromptDismissalTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val receiver = NotificationDismissedReceiver()

    @Before fun answerThePrompt() {
        AuditStores.install(context, enrolled = true)
        onPersistenceWorker { ResearchPersistenceGate.initialize(context) }
        assertTrue(onPersistenceWorker { TargetUserRouter.setTargetUser(context, DeviceUser.STUDY_PARTICIPANT) } is ModuleResult.Ok)
        registerPrivateReceiver(context, receiver, IntentFilter(NOTIFICATION_DELETED_ACTION))
    }

    @After fun tearDown() {
        context.unregisterReceiver(receiver)
        ChronicleDb.getInstance(context).close()
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
    }

    private fun currentUser() = onPersistenceWorker { EnrollmentSettings(context).getCurrentUser() }
    private fun labels() = onPersistenceWorker { ChronicleDb.getInstance(context).userQueueEntryData().getUserTimestamps().size }

    private fun prompt(): PendingIntent {
        val unlock = UnlockDeviceReceiver()
        val manager = context.getSystemService(NotificationManager::class.java)
        Utils.createNotificationChannel(context)
        manager.cancelAll()
        registerSystemBroadcastReceiver(context, unlock, IntentFilter(Intent.ACTION_USER_PRESENT))
        try {
            context.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
            awaitDashboardUi {
                shadowOf(manager).allNotifications.any { it.channelId == IDENTIFY_USER_CHANNEL_ID } &&
                    SharedDevicePromptOutcomes.of(context).openPromptShownAt() != null
            }
        } finally {
            context.unregisterReceiver(unlock)
        }
        return shadowOf(manager).allNotifications.single { it.channelId == IDENTIFY_USER_CHANNEL_ID }.deleteIntent
    }

    private fun swipe(delete: PendingIntent) {
        delete.send()
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(checkNotNull(shadowOf(receiver).originalPendingResult)).future.get(10, TimeUnit.SECONDS)
    }

    @Test fun dismissingTheWhoIsUsingPromptResetsTheDeviceUserToNotSet() {
        val delete = prompt()
        assertEquals(context.packageName, shadowOf(delete).savedIntent.`package`)
        val before = labels()
        swipe(delete)
        assertEquals(DeviceUser.NOT_SET.stored, currentUser())
        assertEquals("the reset is recorded as its own label row", before + 1, labels())
        assertEquals(null, SharedDevicePromptOutcomes.of(context).openPromptShownAt())
        val outcomes = onPersistenceWorker {
            LocalUploadDiagnosticsStore.of(context).pending().mapNotNull { it.detail }.filter { it.promptId != null }
        }
        assertEquals(listOf("DISMISSED", "SHOWN"), outcomes.mapNotNull { it.promptOutcome }.sorted())
        assertEquals(1, outcomes.map { it.promptId }.distinct().size)
    }

    @Test fun settingsAnswerRetiresThePromptAndItsPendingSwipe() {
        val delete = prompt()
        val manager = context.getSystemService(NotificationManager::class.java)
        val before = labels()
        assertTrue(onPersistenceWorker { TargetUserRouter.setTargetUser(context, DeviceUser.SOMEONE_ELSE) } is ModuleResult.Ok)
        val saved = onPersistenceWorker { checkNotNull(SharedDeviceUseSpans.of(context).open()) }
        swipe(delete)
        assertEquals(DeviceUser.SOMEONE_ELSE.stored, currentUser())
        assertEquals(saved, onPersistenceWorker { SharedDeviceUseSpans.of(context).open() })
        assertEquals(null, SharedDevicePromptOutcomes.of(context).openPromptShownAt())
        assertTrue(shadowOf(manager).allNotifications.none { it.channelId == IDENTIFY_USER_CHANNEL_ID })
        assertEquals(before + 1, labels())
        val outcomes = onPersistenceWorker {
            LocalUploadDiagnosticsStore.of(context).pending().mapNotNull { it.detail }.filter { it.promptId != null }
        }
        assertEquals(listOf("ANSWERED", "SHOWN"), outcomes.mapNotNull { it.promptOutcome }.sorted())
        assertEquals(1, outcomes.map { it.promptId }.distinct().size)
    }

    @Test fun differentPromptsHaveDifferentDeleteIntents() {
        val old = prompt()
        val current = prompt()
        assertNotEquals(old, current)
    }
}
