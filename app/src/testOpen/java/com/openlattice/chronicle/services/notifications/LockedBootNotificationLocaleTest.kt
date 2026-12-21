package com.openlattice.chronicle.services.notifications

import android.app.ActivityManager
import android.app.Application
import android.app.LocaleManager
import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.LocaleList
import android.os.Looper
import android.os.UserManager
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import com.openlattice.chronicle.ANDROID_NS
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.R
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.state.CollectionChangeNotifications
import com.openlattice.chronicle.collection.state.CollectionModuleState
import com.openlattice.chronicle.collection.state.ModuleTransition
import com.openlattice.chronicle.collection.state.ModuleTransitionType
import com.openlattice.chronicle.collection.state.ParticipantDecision
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.notifyStoragePause
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.constants.NotificationType
import com.openlattice.chronicle.mergedMainManifest
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.preferences.PARTICIPANT_ID
import com.openlattice.chronicle.preferences.STUDY_ID
import com.openlattice.chronicle.receivers.lifecycle.SurveyNotificationsReceiver
import com.openlattice.chronicle.receivers.lifecycle.UnlockDeviceReceiver
import com.openlattice.chronicle.services.ForegroundCollectionAccess
import com.openlattice.chronicle.services.sensors.HardwareSensorService
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.services.upload.recordCollectionAccessLoss
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.ui.awaitDashboardUi
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNotificationManager
import org.w3c.dom.Element

/** Runs the actual builders while Android still exposes English resources and no per-app override. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], qualifiers = "en-rUS")
class LockedBootNotificationLocaleTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val users = shadowOf(app.getSystemService(UserManager::class.java))
    private val spanish = LocaleList.forLanguageTags("es-CL")
    private val translated = app.createConfigurationContext(Configuration().apply { setLocales(spanish) })

    @Before fun setUp() {
        users.setUserUnlocked(true)
        onPersistenceWorker {
            AuditStores.install(app, enrolled = true, manifestOverrides = mapOf(
                AndroidCollectionSource.QUESTIONNAIRE to AndroidSourceSetting(enabled = true),
                AndroidCollectionSource.SENSOR_ACCELEROMETER to AndroidSourceSetting(enabled = true),
            ))
            ResearchPersistenceGate.resetAfterLocalStoreRecovery()
            ResearchPersistenceGate.initialize(app)
        }
        val locales = app.getSystemService(LocaleManager::class.java)
        locales.applicationLocales = spanish
        deliverLanguageChange()
        locales.applicationLocales = LocaleList.getEmptyLocaleList()
        users.setUserUnlocked(false)
        assertEquals("en", app.resources.configuration.locales[0].language)
        assertTrue(locales.applicationLocales.isEmpty)
    }

    @After fun tearDown() = onPersistenceWorker {
        users.setUserUnlocked(true)
        ChronicleDb.getInstance(app).close()
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
    }

    @Test fun sensorForegroundNotification() {
        val controller = Robolectric.buildService(HardwareSensorService::class.java).create()
        try {
            assertCopy(requireNotNull(shadowOf(controller.get()).lastForegroundNotification),
                R.string.sensor_notification_title, R.string.sensor_notification_message)
        } finally { controller.destroy() }
    }

    @Test fun unlockMonitoringForegroundNotification() {
        val controller = Robolectric.buildService(DeviceUnlockMonitoringService::class.java).create()
        try {
            controller.startCommand(0, 1)
            assertCopy(requireNotNull(shadowOf(controller.get()).lastForegroundNotification),
                R.string.interactivity_monitoring_notification_title, R.string.interactivity_monitoring_notification_message)
        } finally { controller.destroy() }
    }

    @Implements(NotificationManager::class)
    class PromptManager : ShadowNotificationManager() {
        companion object { @Volatile var inTransaction: Boolean? = null }

        @Implementation override fun notify(tag: String?, id: Int, notification: Notification) {
            if (tag == IDENTIFY_USER_NOTIFICATION_TAG) {
                inTransaction = ChronicleDb.getInstance(ApplicationProvider.getApplicationContext()).inTransaction()
            }
            super.notify(tag, id, notification)
        }
    }

    @Config(shadows = [PromptManager::class])
    @Test fun identifyUserPrompt() {
        PromptManager.inTransaction = null
        deliverBroadcast(UnlockDeviceReceiver(), Intent(Intent.ACTION_USER_PRESENT))
        assertCopy(posted(), R.string.on_wake_notification_title, R.string.on_wake_notification_message)
        assertEquals("Prompt diagnostics must not start under Room's writer", false, PromptManager.inTransaction)
    }

    @Test fun storagePauseNotice() {
        assertTrue(onPersistenceWorker { notifyStoragePause(app) })
        assertCopy(posted(), R.string.app_name, R.string.collection_paused_storage)
    }

    @Test fun batteryRestrictionNotice() {
        shadowOf(app.getSystemService(ActivityManager::class.java)).setBackgroundRestricted(true)
        onPersistenceWorker { ForegroundCollectionAccess(LocalUploadModuleFamily.SENSOR).collecting(app) }
        awaitDashboardUi { shadowOf(manager).allNotifications.isNotEmpty() }
        assertCopy(posted(), R.string.notif_action_needed, R.string.notif_battery_restricted)
    }

    @Test fun accessMissingNotice() {
        onPersistenceWorker { recordCollectionAccessLoss(app, sensorStartRefused = true) }
        assertCopy(posted(), R.string.notif_action_needed, R.string.notif_access_missing)
    }

    @Test fun collectionDecisionNotice() {
        val previous = CollectionModuleState.initial(AndroidCollectionSource.USAGE_EVENTS)
        val enabled = previous.copy(serverEnabled = true, appliedVersion = 1)
        dispatchNotice(listOf(ModuleTransition(previous.moduleId, ModuleTransitionType.NEEDS_DECISION, enabled)), previous)
        assertCopy(posted(), R.string.notif_action_needed, R.string.notif_option_added)
        manager.cancelAll()
        dispatchNotice(listOf(ModuleTransition(previous.moduleId, ModuleTransitionType.NEWLY_REQUIRED_NEEDS_CONSENT,
            enabled.copy(requiredApplied = true, appliedVersion = 2))), enabled)
        assertCopy(posted(), R.string.notif_required_title, R.string.notif_required_text)
    }

    @Test fun collectionChangeNotice() {
        val usage = activeModule(AndroidCollectionSource.USAGE_EVENTS)
        val network = activeModule(AndroidCollectionSource.APP_NETWORK_USAGE).copy(requiredApplied = true)
        dispatchNotice(listOf(
            ModuleTransition(usage.moduleId, ModuleTransitionType.NOW_REQUIRED_INFORM, usage.copy(requiredApplied = true)),
            ModuleTransition(network.moduleId, ModuleTransitionType.NOW_OPTIONAL_INFORM, network.copy(requiredApplied = false)),
        ), usage, network)
        assertCopy(posted(), R.string.notif_collection_updated, R.string.notif_changed_both)
    }

    @Test fun collectionDisabledNotice() {
        val active = activeModule(AndroidCollectionSource.USAGE_EVENTS)
        dispatchNotice(listOf(ModuleTransition(active.moduleId, ModuleTransitionType.FORCIBLY_DISABLED,
            CollectionModuleState.initial(active.moduleId))), active)
        assertCopy(posted(), R.string.notif_collection_updated, R.string.notif_option_off)
    }

    @Test fun surveyAndQuestionnaireRemindersIncludingTheirPublicCopy() {
        for ((type, message) in listOf(NotificationType.AWARENESS to R.string.reminder_tap_survey,
            NotificationType.QUESTIONNAIRE to R.string.reminder_tap_questionnaire)) {
            val details = NotificationDetails("sample", type, "FREQ=DAILY", "Study title", "Old alarm text", unansweredDays = true)
            deliverBroadcast(SurveyNotificationsReceiver(), reminderIntent(details))
            val notification = posted()
            assertEquals(details.title, notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals(translated.getString(message), notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertCopy(notification.publicVersion, R.string.app_name, R.string.reminder_public_message)
            manager.cancelAll()
        }
    }

    @Test fun notificationChannelLabels() {
        app.createLocalizedNotificationChannels()
        for ((channel, name, description) in listOf(
            Triple(CHANNEL_ID, R.string.channel_name, R.string.channel_description),
            Triple(IDENTIFY_USER_CHANNEL_ID, R.string.identify_user_channel_name, R.string.identify_user_channel_description),
            Triple(UNLOCK_MONITORING_CHANNEL_ID, R.string.unlock_monitoring_channel_name, R.string.unlock_monitoring_channel_description),
        )) {
            val actual = manager.getNotificationChannel(channel)
            assertEquals(translated.getString(name), actual.name.toString())
            assertEquals(translated.getString(description), actual.description)
        }
    }

    private fun posted(): Notification = shadowOf(manager).allNotifications.single()

    private fun deliverLanguageChange() {
        val receivers = mergedMainManifest().getElementsByTagName("receiver")
        val intent = Intent(Intent.ACTION_LOCALE_CHANGED).setPackage(app.packageName)
        for (i in 0 until receivers.length) {
            val receiver = receivers.item(i) as Element
            val actions = receiver.getElementsByTagName("action")
            if ((0 until actions.length).none { (actions.item(it) as Element).getAttributeNS(ANDROID_NS, "name") == intent.action }) continue
            val type = Class.forName(receiver.getAttributeNS(ANDROID_NS, "name")).asSubclass(BroadcastReceiver::class.java)
            type.getConstructor().newInstance().onReceive(app, intent)
        }
    }

    private fun dispatchNotice(transitions: List<ModuleTransition>, vararg previous: CollectionModuleState) = onPersistenceWorker {
        CollectionChangeNotifications(app) {}.dispatch(transitions, previous.associateBy { it.moduleId })
    }

    private fun activeModule(module: AndroidCollectionSource) = CollectionModuleState.initial(module).copy(
        serverEnabled = true, decision = ParticipantDecision.ACCEPTED, decidedAtEpochMillis = 1, appliedVersion = 1,
    )

    private fun deliverBroadcast(receiver: BroadcastReceiver, intent: Intent) {
        app.registerReceiver(receiver, IntentFilter(requireNotNull(intent.action)), Context.RECEIVER_NOT_EXPORTED)
        try {
            app.sendBroadcast(intent.setPackage(app.packageName))
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(requireNotNull(shadowOf(receiver).originalPendingResult)).future.get(10, TimeUnit.SECONDS)
        } finally { app.unregisterReceiver(receiver) }
    }

    private fun reminderIntent(details: NotificationDetails) = onPersistenceWorker {
        val owner = checkNotNull(ResearchPersistenceGate.captureOwner(app))
        val scope = checkNotNull(ResearchPersistenceGate.observationScope(app, AndroidCollectionSource.QUESTIONNAIRE))
        EnrollmentSettings(app).setMobileReminderRequestCodes(setOf(details.requestCode()))
        Intent(SURVEY_NOTIFICATION_ACTION)
            .putExtra(SURVEY_ENROLLMENT_SCOPE, scope.key)
            .putExtra(NOTIFICATION_DETAILS, Gson().toJson(details))
            .putExtra(STUDY_ID, owner.studyId)
            .putExtra(PARTICIPANT_ID, owner.participantId)
    }

    private fun assertCopy(notification: Notification, title: Int, text: Int) {
        assertEquals(translated.getString(title), notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(translated.getString(text), notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.let {
            assertEquals(translated.getString(text), it.toString())
        }
    }
}
