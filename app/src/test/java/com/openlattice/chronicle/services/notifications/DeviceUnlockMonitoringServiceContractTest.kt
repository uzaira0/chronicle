package com.openlattice.chronicle.services.notifications

import com.openlattice.chronicle.preferences.IDENTIFY_USER
import com.openlattice.chronicle.preferences.SHARED_DEVICE
import com.openlattice.chronicle.services.upload.DeviceSharingReporter
import com.openlattice.chronicle.collection.identification.SharedDeviceUseSpans
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.ParticipantDecision
import android.Manifest
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.Application
import android.app.Activity
import android.app.ForegroundServiceStartNotAllowedException
import android.app.LocaleManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.os.LocaleList
import android.os.Looper
import android.os.PowerManager
import android.os.UserManager
import androidx.core.app.ServiceCompat
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.R
import com.openlattice.chronicle.UserIdentificationActivity
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.lifecycle.LIFECYCLE_DEDUPE_WINDOW_MS
import com.openlattice.chronicle.collection.lifecycle.LIFECYCLE_DEDUPE_KEY_PREFIX
import android.os.BatteryManager
import com.openlattice.chronicle.collection.identification.TargetUserRouter
import com.openlattice.chronicle.collection.identification.DeviceUser
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.collection.state.StorageAdmission
import com.openlattice.chronicle.collection.state.notifyStoragePause
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.preferences.EncryptedPrefsHelper
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.preferences.PARTICIPANT_ID
import com.openlattice.chronicle.publishSystemStickyBroadcast
import com.openlattice.chronicle.receivers.lifecycle.DeviceLifecycleReceiver
import com.openlattice.chronicle.receivers.lifecycle.NotificationDismissedReceiver
import com.openlattice.chronicle.receivers.lifecycle.PowerSaveModeReceiver
import com.openlattice.chronicle.receivers.lifecycle.UnlockDeviceReceiver
import com.openlattice.chronicle.sensors.UsageEventsChronicleSensor
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.services.lifecycle.INTERACTION_POWER_SAVE_MODE_ON
import com.openlattice.chronicle.services.lifecycle.INTERACTION_POWER_SAVE_MODE_OFF
import com.openlattice.chronicle.services.lifecycle.ACTION_CONNECTIVITY_CHANGE
import com.openlattice.chronicle.services.lifecycle.INTERACTION_LOW_MEMORY
import com.openlattice.chronicle.services.lifecycle.deviceLifecycleIntentFilter
import com.openlattice.chronicle.services.lifecycle.storedLifecycleEvents
import com.openlattice.chronicle.utils.Utils
import java.time.Duration
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowUsageStatsManager
import org.robolectric.shadows.ShadowLog
import com.openlattice.chronicle.ui.awaitDashboardUi
import com.openlattice.chronicle.utils.registerSystemBroadcastReceiver
import com.openlattice.chronicle.services.lifecycle.DeviceLifecycleEventRecorder
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadDiagnosticsStore
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily

internal fun startMonitoringCommand(service: DeviceUnlockMonitoringService, intent: Intent?, startId: Int): Int {
    val tag = DeviceUnlockMonitoringService::class.java.name
    val before = ShadowLog.getLogsForTag(tag).size
    val result = service.onStartCommand(intent, 0, startId)
    if (result == android.app.Service.START_STICKY) {
        awaitDashboardUi(attempts = 1000) { ShadowLog.getLogsForTag(tag).size > before }
    }
    return result
}

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34], shadows = [EnrollmentTestStores.LifecycleModules::class])
class DeviceUnlockMonitoringServiceContractTest {
    // Resuming a study refreshes sensor availability through WorkManager.
    @get:Rule val workManagerRule = WorkManagerRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val previousUser = DeviceUser.STUDY_PARTICIPANT

    @Before fun setUp() = onPersistenceWorker {
        AuditStores.install(app, enrolled = true)
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
        ResearchPersistenceGate.initialize(app)
        Utils.createNotificationChannel(app)
        assertTrue(TargetUserRouter.setTargetUser(app, previousUser) is ModuleResult.Ok)
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
    }

    @After fun tearDown() = onPersistenceWorker<Unit> {
        // onDestroy queues a final user reset. Let that write and its gate callbacks finish before closing Room.
        val database = ChronicleDb.getInstance(app)
        val close = FutureTask { database.close() }
        try {
            DeviceUnlockMonitoringService.afterPendingAuthorizations {
                ResearchPersistenceGate.executeAsync { close.run() }
            }
            close.get(10, TimeUnit.SECONDS)
        } finally {
            EnrollmentTestStores.db = null
            EnrollmentTestStores.prefs = null
            ResearchPersistenceGate.resetAfterLocalStoreRecovery()
        }
    }

    @Test
    fun foregroundNotificationCreatesAndUsesTheCanonicalSilentChannel() {
        manager.deleteNotificationChannel(UNLOCK_MONITORING_CHANNEL_ID)
        val controller = startForReboot()
        try {
            val notification = requireNotNull(shadowOf(controller.get()).lastForegroundNotification)
            assertEquals(UNLOCK_MONITORING_CHANNEL_ID, notification.channelId)
            assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(notification.channelId).importance)
            assertEquals(app.getString(R.string.interactivity_monitoring_notification_title),
                notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        } finally { controller.destroy() }
    }

    /** Android can demote a running monitor (background usage toggled off and on); the next start must promote it again. */
    @Test
    fun everyStartPromotesAgainAfterAndroidDemotesTheMonitor() {
        val controller = startForReboot()
        try {
            val service = controller.get()
            ServiceCompat.stopForeground(service, ServiceCompat.STOP_FOREGROUND_REMOVE)
            assertTrue(DeviceUnlockMonitoringService.startAuthorizedService(app))
            startMonitoringCommand(service, requireNotNull(shadowOf(app).nextStartedService), 2)
            assertFalse(shadowOf(service).isForegroundStopped)
            assertEquals(UNLOCK_MONITORING_CHANNEL_ID, shadowOf(service).lastForegroundNotification?.channelId)
            ServiceCompat.stopForeground(service, ServiceCompat.STOP_FOREGROUND_REMOVE)
            assertEquals(android.app.Service.START_STICKY, startMonitoringCommand(service, null, 3))
            assertFalse(shadowOf(service).isForegroundStopped)
            assertEquals(4, monitoringReceivers().size)
        } finally { controller.destroy() }
    }

    @Test fun androidStoppingTheRestrictedMonitorRecordsLossAndPostsOneNotice() {
        val controller = startForReboot()
        val activityManager = shadowOf(app.getSystemService(ActivityManager::class.java))
        activityManager.setBackgroundRestricted(true)
        try {
            startMonitoringCommand(controller.get(), Intent(), 2)
        } finally {
            controller.destroy()
        }
        assertEquals(1, unlockMonitoringAccessLosses())
        val notice = shadowOf(manager).allNotifications.single {
            it.extras.getCharSequence(Notification.EXTRA_TEXT)?.contains("Unrestricted") == true
        }
        assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            shadowOf(notice.contentIntent).savedIntent.action)
    }

    @Test fun unexpectedMonitorDestructionRecordsLossWithoutABatteryNotice() {
        startForReboot().destroy()
        assertEquals(1, unlockMonitoringAccessLosses())
        assertTrue(shadowOf(manager).allNotifications.none {
            it.extras.getCharSequence(Notification.EXTRA_TEXT)?.contains("Unrestricted") == true
        })
    }

    @Test fun ourOwnMonitorStopDoesNotRecordAccessLoss() {
        val controller = startForReboot()
        DeviceUnlockMonitoringService.stopService(app)
        controller.destroy()
        assertEquals(0, unlockMonitoringAccessLosses())
    }

    private fun unlockMonitoringAccessLosses(): Int {
        val drained = CountDownLatch(1)
        ResearchPersistenceGate.executeAsync { drained.countDown() }
        assertTrue(drained.await(5, TimeUnit.SECONDS))
        return onPersistenceWorker {
            LocalUploadDiagnosticsStore.of(app).recent().filter {
                it.moduleFamily == LocalUploadModuleFamily.USAGE_LIFECYCLE.name &&
                    it.issue == LocalOperationalIssue.COLLECTION_ACCESS_MISSING.name
            }.sumOf { it.count }
        }
    }

    @Test
    fun rebootIdentificationBroadcastHasTheCorrectActionAndExplicitPackage() {
        val controller = startForReboot()
        try {
            val action = app.getString(R.string.action_identify_after_reboot)
            val broadcast = shadowOf(app).broadcastIntents.single { it.action == action }
            assertEquals(app.packageName, broadcast.`package`)
            assertEquals(4, monitoringReceivers().size)
        } finally { controller.destroy() }
        assertTrue(monitoringReceivers().isEmpty())
    }

    @Test
    fun identificationReceiversAndRebootPromptWaitForAuthorization() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val controller = startForReboot()
        try {
            assertRunsOnlyForDeviceState(controller)
        } finally { controller.destroy() }
    }

    /**
     * When only Battery is enabled, the monitor keeps the lifecycle receiver running. It records each battery
     * change on receipt without showing a Shared Device Use prompt.
     */
    @Test fun withSharedDeviceUseOffBatteryAloneKeepsTheDeviceStateReceiver() {
        decline(AndroidCollectionSource.USER_IDENTIFICATION, AndroidCollectionSource.CONNECTIVITY,
            AndroidCollectionSource.DEVICE_SETTINGS, AndroidCollectionSource.DEVICE_LIFECYCLE)
        assertTrue(onPersistenceWorker { deviceMonitoringMayRun(app) && !userIdentificationMonitorRetained(app) })
        val controller = startForReboot()
        try {
            assertFalse(shadowOf(controller.get()).isStoppedBySelf)
            assertEquals(listOf(DeviceLifecycleReceiver::class.java),
                monitoringReceivers().map { it.broadcastReceiver.javaClass })
            assertEquals(0, identifyPrompts())
            stickyBattery()
            val before = System.currentTimeMillis()
            deliverThroughRegisteredReceivers(Intent.ACTION_BATTERY_LOW)
            awaitDashboardUi(attempts = 1000) {
                onPersistenceWorker { ChronicleDb.getInstance(app).batterySampleDao().getOldest(10) }.isNotEmpty()
            }
            val rows = onPersistenceWorker { ChronicleDb.getInstance(app).batterySampleDao().getOldest(10) }
            assertEquals(listOf("BATTERY_LOW"), rows.map { it.trigger })
            assertTrue(java.time.OffsetDateTime.parse(rows.single().timestamp).toInstant().toEpochMilli() >= before)
        } finally { controller.destroy() }
        assertTrue(monitoringReceivers().isEmpty())
    }

    /** With Shared Device Use and every device-state type off, the monitor has nothing to do and registers nothing. */
    @Test fun withNoJobLeftTheMonitorStopsWithoutReceivers() {
        decline(AndroidCollectionSource.USER_IDENTIFICATION, *DEVICE_STATE_SOURCES.toTypedArray())
        val controller = startForReboot()
        try {
            assertStopsWithoutReceivers(controller)
        } finally { controller.destroy() }
    }

    private fun decline(vararg sources: AndroidCollectionSource) = onPersistenceWorker {
        val dao = ChronicleDb.getInstance(app).collectionModuleStateDao()
        sources.forEach { source -> dao.get(source.id)?.let { dao.upsert(it.copy(decision = ParticipantDecision.DECLINED.name)) } }
        ResearchPersistenceGate.initialize(app)
    }

    /** The lifecycle receiver as HardwareSensorService registers it: Battery Saver rows, none while paused. */
    @Test fun lifecycleReceiverRecordsBatterySaverAndNothingWhilePaused() {
        val receiver = registerLifecycleReceiver()
        try {
            val power = shadowOf(app.getSystemService(PowerManager::class.java))
            for (enabled in listOf(true, false)) {
                power.setIsPowerSaveMode(enabled)
                app.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
                shadowOf(Looper.getMainLooper()).idle()
                awaitLifecycleWrites()
            }
            assertEquals(listOf(INTERACTION_POWER_SAVE_MODE_ON, INTERACTION_POWER_SAVE_MODE_OFF),
                lifecycleEvents().map { it.interactionType })
            setParticipation(ParticipationStatus.PAUSED)
            // A paused study records nothing.
            power.setIsPowerSaveMode(true)
            app.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
            shadowOf(Looper.getMainLooper()).idle()
            setParticipation(ParticipationStatus.ENROLLED)
            awaitLifecycleWrites()
            assertEquals(listOf(INTERACTION_POWER_SAVE_MODE_ON, INTERACTION_POWER_SAVE_MODE_OFF),
                lifecycleEvents().map { it.interactionType })
        } finally { app.unregisterReceiver(receiver) }
    }

    @Test fun batterySaverBroadcastAndTheNextStateSnapshotRecordOneTransition() {
        val receiver = registerLifecycleReceiver()
        try {
            shadowOf(app.getSystemService(PowerManager::class.java)).setIsPowerSaveMode(true)
            app.sendBroadcast(Intent(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
            shadowOf(Looper.getMainLooper()).idle()
            awaitLifecycleWrites()
            // Past the time-window dedupe, so only the shared Battery Saver state can suppress the snapshot.
            Thread.sleep(LIFECYCLE_DEDUPE_WINDOW_MS + 1)
            app.sendBroadcast(Intent(ACTION_CONNECTIVITY_CHANGE))
            shadowOf(Looper.getMainLooper()).idle()
            awaitLifecycleWrites()
            assertEquals(listOf(INTERACTION_POWER_SAVE_MODE_ON), lifecycleEvents().map { it.interactionType }
                .filter { it == INTERACTION_POWER_SAVE_MODE_ON || it == INTERACTION_POWER_SAVE_MODE_OFF })
        } finally { app.unregisterReceiver(receiver) }
    }

    @Test fun delayedLifecycleExecutorPreservesReceiptTimesAndRepeatedTransitions() {
        stickyBattery()
        val receiver = registerLifecycleReceiver()
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        DeviceLifecycleEventRecorder.recordObserved(app) {
            blocked.countDown(); check(release.await(10, TimeUnit.SECONDS)); emptyList()
        }
        assertTrue(blocked.await(10, TimeUnit.SECONDS))
        try {
            val receipts = mutableListOf<LongRange>()
            for (action in listOf(Intent.ACTION_POWER_CONNECTED, Intent.ACTION_POWER_DISCONNECTED, Intent.ACTION_POWER_CONNECTED)) {
                val receivedAt = System.currentTimeMillis()
                app.sendBroadcast(Intent(action))
                shadowOf(Looper.getMainLooper()).idle()
                DeviceLifecycleEventRecorder.recordAsync(app, DeviceLifecycleEventRecorder.lowMemoryEvent(10))
                receipts += receivedAt..System.currentTimeMillis()
                Thread.sleep(LIFECYCLE_DEDUPE_WINDOW_MS + 1)
            }
            release.countDown()
            awaitLifecycleWrites()
            val events = lifecycleEvents()
            assertReceiptTimes(events.filter { it.interactionType != INTERACTION_LOW_MEMORY }, receipts)
            assertReceiptTimes(events.filter { it.interactionType == INTERACTION_LOW_MEMORY }, receipts)
        } finally { release.countDown(); awaitLifecycleWrites(); app.unregisterReceiver(receiver) }
    }

    /** U2: the identification switch and current-user mirror keep the preference keys earlier builds wrote. */
    @Test fun identificationPreferencesUseTheKeysEarlierBuildsWrote() = onPersistenceWorker {
        val prefs = EncryptedPrefsHelper.getEncryptedPrefs(app)
        prefs.edit().putBoolean("identify_user", false).commit()
        assertFalse(EnrollmentSettings(app).isUserIdentificationEnabled())
        prefs.edit().putBoolean("identify_user", true).commit()
        assertTrue(EnrollmentSettings(app).isUserIdentificationEnabled())
        EnrollmentSettings(app).setTargetUser("alice")
        assertEquals("alice", prefs.getString("current_user", null))
    }

    /**
     * A remote pause stops prompts and collection but not the monitor: Android may refuse a background
     * foreground-service start at resume, so a stopped monitor would stay stopped until Chronicle is opened.
     */
    @Test fun remotePauseResumeKeepsUnlockMonitoringRecoverable() {
        val controller = startForReboot()
        var stopped = false
        val refusingStarts = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(service: Intent): ComponentName? =
                throw ForegroundServiceStartNotAllowedException("Test background start refusal")
        }
        fun reconcileInBackground(startId: Int) {
            onPersistenceWorker { DeviceUnlockMonitoringService.reconcile(refusingStarts) }
            if (monitorStopped()) {
                stopped = true; controller.destroy()
            }
            if (stopped) return
            // The redelivered start a sticky restart or settings sync produces.
            startMonitoringCommand(controller.get(), Intent(), startId)
        }
        try {
            manager.cancelAll()
            setParticipation(ParticipationStatus.PAUSED)
            reconcileInBackground(2)
            assertFalse("a pause keeps the monitor", stopped)
            assertEquals("a pause keeps every receiver", 4, monitoringReceivers().size)
            unlockThroughRegisteredReceivers()
            assertEquals("no prompt while paused", 0, identifyPrompts())

            setParticipation(ParticipationStatus.ENROLLED)
            reconcileInBackground(3)
            assertEquals("resume keeps every receiver", 4, monitoringReceivers().size)
            unlockThroughRegisteredReceivers()
            assertEquals("the next unlock after resume prompts", 1, identifyPrompts())

            setParticipation(ParticipationStatus.COLLECTION_COMPLETED)
            reconcileInBackground(4)
            assertTrue("a terminal state stops the monitor", stopped)
        } finally { if (!stopped) controller.destroy() }
    }

    /** With Shared Device Use declined, enrolling again after a stopping status starts the monitor for device state. */
    @Test fun reEnrollingStartsTheMonitorForDeviceStateAlone() {
        decline(AndroidCollectionSource.USER_IDENTIFICATION)
        val controller = startForReboot()
        setParticipation(ParticipationStatus.COLLECTION_COMPLETED)
        assertTrue("a stopping status stops the monitor", monitorStopped())
        controller.destroy()
        generateSequence { shadowOf(app).nextStartedService }.toList()
        setParticipation(ParticipationStatus.ENROLLED)
        assertEquals(DeviceUnlockMonitoringService::class.java.name, shadowOf(app).nextStartedService?.component?.className)
    }

    /** A full disk refuses research writes; it does not end the shared-device monitor. */
    @Test fun aStorageRefusalKeepsTheMonitorAndItsReceivers() {
        val controller = startForReboot()
        try {
            onPersistenceWorker { assertFalse(StorageAdmission.allowed(app, 0L)) }
            unlockThroughRegisteredReceivers()
            assertFalse("a storage refusal keeps the monitor", monitorStopped())
            assertEquals(4, monitoringReceivers().size)
        } finally { onPersistenceWorker { StorageAdmission.clear(app) }; controller.destroy() }
    }

    /** A status the monitor does not survive stops it; ENROLLED after it asks Android to start it again. */
    @Test fun enrolledAfterAStoppingStatusStartsTheMonitorAgain() {
        for (stopping in listOf(ParticipationStatus.COLLECTION_COMPLETED, ParticipationStatus.NOT_ENROLLED)) {
            val controller = startForReboot()
            setParticipation(stopping)
            assertTrue("$stopping stops the monitor", monitorStopped())
            controller.destroy()
            generateSequence { shadowOf(app).nextStartedService }.toList()
            setParticipation(ParticipationStatus.ENROLLED)
            assertEquals("ENROLLED after $stopping", DeviceUnlockMonitoringService::class.java.name,
                shadowOf(app).nextStartedService?.component?.className)
        }
    }

    /** Other services (the sensor service on a pause) may be stopped too; only this monitor counts. */
    private fun monitorStopped() = generateSequence { shadowOf(app).nextStoppedService }.toList()
        .any { it.component?.className == DeviceUnlockMonitoringService::class.java.name }

    private fun setParticipation(status: ParticipationStatus) = assertTrue(onPersistenceWorker {
        ResearchPersistenceGate.applyParticipationStatus(app, ChronicleDb.getInstance(app).uploadServerDao().getConfiguredServer()!!,
            ResearchErasureFence(app).settingsGeneration(), status, emptyList())
    })

    private fun unlockThroughRegisteredReceivers() = deliverThroughRegisteredReceivers(Intent.ACTION_USER_PRESENT)

    private fun deliverThroughRegisteredReceivers(action: String) {
        val delivered = CountDownLatch(1)
        app.sendOrderedBroadcast(Intent(action), null, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { delivered.countDown() }
        }, null, Activity.RESULT_OK, null, null)
        awaitDashboardUi(attempts = 1000) { delivered.count == 0L }
    }

    private fun identifyPrompts() = shadowOf(manager).allNotifications.count { it.channelId == IDENTIFY_USER_CHANNEL_ID }

    private fun awaitLifecycleWrites() {
        // An observation can enqueue its persistence after the first callback.
        repeat(2) {
            val delivered = CountDownLatch(1)
            DeviceLifecycleEventRecorder.recordObserved(app) { delivered.countDown(); emptyList() }
            assertTrue("lifecycle observations reached persistence", delivered.await(10, TimeUnit.SECONDS))
        }
    }

    private fun lifecycleEvents(): List<ExtractedUsageEvent> = onPersistenceWorker { storedLifecycleEvents(ChronicleDb.getInstance(app)) }

    /** A Battery reading for the change rows to carry; Robolectric publishes no ACTION_BATTERY_CHANGED by itself. */
    private fun stickyBattery() = publishSystemStickyBroadcast(app, Intent(Intent.ACTION_BATTERY_CHANGED)
        .putExtra(BatteryManager.EXTRA_LEVEL, 40).putExtra(BatteryManager.EXTRA_SCALE, 100)
        .putExtra(BatteryManager.EXTRA_VOLTAGE, 3_900).putExtra(BatteryManager.EXTRA_TEMPERATURE, 300)
        .putExtra(BatteryManager.EXTRA_PLUGGED, 0)
        .putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING))

    private fun assertReceiptTimes(events: List<ExtractedUsageEvent>, receipts: List<LongRange>) {
        assertEquals(receipts.size, events.size)
        events.zip(receipts).forEach { (event, receipt) ->
            assertTrue("${event.timestamp} must fall within receipt $receipt", event.timestamp.toInstant().toEpochMilli() in receipt)
        }
        // The dedupe state of the latest row's kind was written with it, at the same instant.
        val latest = events.last()
        val observed = onPersistenceWorker {
            ChronicleDb.getInstance(app).openHelper.readableDatabase.query(
                "SELECT max(observedAt) FROM lifecycle_state WHERE key LIKE ?",
                arrayOf("$LIFECYCLE_DEDUPE_KEY_PREFIX${latest.interactionType}:%")).use { it.moveToFirst(); it.getLong(0) }
        }
        assertEquals(latest.timestamp.toInstant().toEpochMilli(), observed)
    }

    @Test fun delayedConnectivitySnapshotsKeepTheStateAndTimeObservedAtReceipt() {
        val receiver = registerLifecycleReceiver()
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        DeviceLifecycleEventRecorder.recordObserved(app) {
            blocked.countDown(); check(release.await(10, TimeUnit.SECONDS)); emptyList()
        }
        assertTrue(blocked.await(10, TimeUnit.SECONDS))
        try {
            val receipts = mutableListOf<LongRange>()
            val power = shadowOf(app.getSystemService(PowerManager::class.java))
            // Battery and network never change and Battery Saver repeats once: only state changes persist.
            for (enabled in listOf(true, true, false, true)) {
                power.setIsPowerSaveMode(enabled)
                val receivedAt = System.currentTimeMillis()
                app.sendBroadcast(Intent(ACTION_CONNECTIVITY_CHANGE))
                shadowOf(Looper.getMainLooper()).idle()
                receipts += receivedAt..System.currentTimeMillis()
                Thread.sleep(LIFECYCLE_DEDUPE_WINDOW_MS + 1)
            }
            release.countDown()
            awaitLifecycleWrites()
            val events = lifecycleEvents()
            // The network never changes: one Connection Status row.
            assertEquals(1, events.count { it.activityClass?.startsWith("network:") == true })
            // Robolectric publishes no ACTION_BATTERY_CHANGED: an unknown battery gives no Battery row.
            assertEquals(0, events.count { it.activityClass?.startsWith("battery:") == true })
            // Battery Saver changes seen at a connection change are Settings History rows, timed at receipt.
            val powerEvents = events.filter { it.activityClass?.startsWith("power-save:") == true }
            assertEquals(listOf("power-save:on", "power-save:off", "power-save:on"), powerEvents.map { it.activityClass })
            assertReceiptTimes(powerEvents, receipts.filterIndexed { index, _ -> index != 1 })
        } finally { release.countDown(); awaitLifecycleWrites(); app.unregisterReceiver(receiver) }
    }

    @Test fun requiredIdentificationFollowsSharingAndPreservesOtherMonitors() = onPersistenceWorker {
        val dao = ChronicleDb.getInstance(app).collectionModuleStateDao()
        dao.upsert(dao.get(AndroidCollectionSource.USER_IDENTIFICATION.id)!!.copy(requiredApplied = true))
        val prefs = EncryptedPrefsHelper.getEncryptedPrefs(app)
        prefs.edit().putBoolean(IDENTIFY_USER, false).commit()
        val owner = DeviceSharingReporter.ownerKey(app)
        val prompts = SharedDevicePromptOutcomes.of(app)
        assertTrue(userIdentificationMayRun(app))
        assertTrue(SharedDeviceUseSpans.of(app).open() != null)
        prompts.shown()
        DeviceSharingReporter.save(app, false, owner)
        assertEquals(null, prompts.openPromptShownAt())
        assertEquals(null, SharedDeviceUseSpans.of(app).open())
        assertFalse(userIdentificationMayRun(app))
        assertFalse(userIdentificationMonitorRetained(app))
        assertTrue(deviceMonitoringMayRun(app))
        assertTrue(TargetUserRouter.setTargetUser(app, previousUser) is ModuleResult.Skipped)
        DeviceSharingReporter.save(app, true, owner)
        assertTrue(userIdentificationMayRun(app))
        assertEquals(listOf(false, true), EnrollmentSettings(app).pendingSharingAnswers().map { it.sharedDevice })
        prefs.edit().remove(SHARED_DEVICE).commit()
        assertFalse(userIdentificationMayRun(app))
    }

    @Test fun disabledIdentificationNeverPromptsAndStopsTheMonitor() {
        onPersistenceWorker {
            val dao = ChronicleDb.getInstance(app).collectionModuleStateDao()
            dao.upsert(dao.get(AndroidCollectionSource.USER_IDENTIFICATION.id)!!.copy(serverEnabled = false))
            ResearchPersistenceGate.initialize(app)
        }
        receiveUnlock()
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        val controller = startForReboot()
        try {
            assertRunsOnlyForDeviceState(controller)
        } finally { controller.destroy() }
    }

    @Test fun targetUserWritesCannotCrossTheEnrollmentBoundary() = onPersistenceWorker {
        val queue = ChronicleDb.getInstance(app).userQueueEntryData()
        val before = queue.getUserTimestamps()
        ResearchPersistenceGate.stop {
            EncryptedPrefsHelper.getEncryptedPrefs(app).edit().remove(PARTICIPANT_ID).commit()
        }
        assertTrue(TargetUserRouter.setTargetUser(app, DeviceUser.SOMEONE_ELSE) is ModuleResult.Skipped)
        assertEquals(before, queue.getUserTimestamps())
    }

    @Test
    fun identificationRequiresActiveEnrollmentLocalOptInAndNotificationDelivery() = onPersistenceWorker {
        assertTrue(userIdentificationMayRun(app))
        // A channel Chronicle has not created yet is created, not read as blocked.
        manager.deleteNotificationChannel(IDENTIFY_USER_CHANNEL_ID)
        assertTrue(userIdentificationMayRun(app))
        val prefs = EncryptedPrefsHelper.getEncryptedPrefs(app)
        prefs.edit().putBoolean(IDENTIFY_USER, false).commit()
        assertFalse(userIdentificationMayRun(app))
        prefs.edit().putBoolean(IDENTIFY_USER, true).commit()
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(userIdentificationMayRun(app))
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(userIdentificationMayRun(app))
        shadowOf(manager).setNotificationsEnabled(true)
        assertTrue(userIdentificationMayRun(app))
        // A channel the participant blocked stays blocked (Android restores a recreated channel's settings).
        val channel = manager.getNotificationChannel(IDENTIFY_USER_CHANNEL_ID)
        manager.deleteNotificationChannel(IDENTIFY_USER_CHANNEL_ID)
        manager.createNotificationChannel(NotificationChannel(channel.id, channel.name, NotificationManager.IMPORTANCE_NONE))
        assertFalse(userIdentificationMayRun(app))
        ResearchPersistenceGate.stop { prefs.edit().remove(PARTICIPANT_ID).commit() }
        assertFalse(userIdentificationMayRun(app))
    }

    @Test
    fun postedIdentifyPromptResetsTheUserInEveryBuild() {
        receiveUnlock()
        val notification = shadowOf(manager).allNotifications.single()
        assertEquals(IDENTIFY_USER_CHANNEL_ID, notification.channelId)
        assertEquals(app.getString(R.string.on_wake_notification_title),
            notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(app.getString(R.string.on_wake_notification_message),
            notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        assertEquals(DeviceUser.NOT_SET.stored, EnrollmentSettings(app).getCurrentUser())
    }

    @Test fun bootPromptAndStorageNoticeUseAppLanguageWithEnglishApplicationResources() {
        val spanish = LocaleList.forLanguageTags("es-CL")
        app.getSystemService(LocaleManager::class.java).applicationLocales = spanish
        val localized = app.createConfigurationContext(Configuration().apply { setLocales(spanish) })
        assertTrue(app.getString(R.string.on_wake_notification_title) != localized.getString(R.string.on_wake_notification_title))

        val controller = startForReboot()
        try {
            val prompt = shadowOf(manager).allNotifications.single { it.channelId == IDENTIFY_USER_CHANNEL_ID }
            assertEquals(localized.getString(R.string.on_wake_notification_title),
                prompt.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals(localized.getString(R.string.on_wake_notification_message),
                prompt.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
            assertTrue(onPersistenceWorker { notifyStoragePause(app) })
            val notice = shadowOf(manager).allNotifications.single { it.channelId == CHANNEL_ID }
            assertEquals(localized.getString(R.string.collection_paused_storage),
                notice.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        } finally { controller.destroy() }
    }

    @Test fun lockedNotificationUsesCachedAppLanguageAndClearingPreferenceClearsTheCache() {
        val users = shadowOf(app.getSystemService(UserManager::class.java))
        users.setUserUnlocked(true)
        val locales = app.getSystemService(LocaleManager::class.java)
        locales.applicationLocales = LocaleList.forLanguageTags("es-CL")
        val changed = Intent(Intent.ACTION_LOCALE_CHANGED)
        NotificationLocaleReceiver().onReceive(app, changed)

        locales.applicationLocales = LocaleList.getEmptyLocaleList()
        users.setUserUnlocked(false)
        assertEquals("es-CL", app.notificationContext().resources.configuration.locales[0].toLanguageTag())

        users.setUserUnlocked(true)
        NotificationLocaleReceiver().onReceive(app, changed)
        users.setUserUnlocked(false)
        assertEquals(app.resources.configuration.locales, app.notificationContext().resources.configuration.locales)
    }

    /**
     * One prompt per unlock, posted at unlock: the screen turning on behind the lock screen posts
     * nothing, so the first copy a participant sees is the heads-up after unlock, and one tap on it
     * opens the device-user chooser itself. Receivers are registered exactly as the monitor does.
     */
    @Test
    fun screenOnBehindTheLockScreenPostsNothingAndUnlockPostsOnePromptThatOpensTheChooser() {
        val receiver = UnlockDeviceReceiver()
        val filter = IntentFilter().apply {
            (UnlockDeviceReceiver.getValidReceiverActions(app) - app.getString(R.string.action_identify_after_reboot))
                .forEach(::addAction)
        }
        registerSystemBroadcastReceiver(app, receiver, filter)
        try {
            deliverThroughRegisteredReceivers(Intent.ACTION_SCREEN_ON)
            assertEquals("screen-on behind the lock screen posted a prompt", 0, identifyPrompts())
            deliverThroughRegisteredReceivers(Intent.ACTION_USER_PRESENT)
            assertEquals(1, identifyPrompts())
        } finally { app.unregisterReceiver(receiver) }
        val prompt = shadowOf(manager).allNotifications.single { it.channelId == IDENTIFY_USER_CHANNEL_ID }
        assertEquals(UserIdentificationActivity::class.java.name,
            shadowOf(prompt.contentIntent).savedIntent.component?.className)
        assertTrue(shadowOf(prompt.contentIntent).isActivity)
    }

    @Test
    fun suppressedIdentifyPromptPreservesHistoricalUsageAndLeavesLaterUsageUnassigned() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowSystemClock.advanceBy(Duration.ofMillis(10))
        receiveUnlock()
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        assertEquals(DeviceUser.NOT_SET.stored, EnrollmentSettings(app).getCurrentUser())
        assertUsageHistoryEndsUnassigned()
    }

    @Test
    fun losingMonitoringDeliveryResetsAttributionWithoutAnUnlock() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        ShadowSystemClock.advanceBy(Duration.ofMillis(10))
        val controller = startForReboot()
        try { assertUsageHistoryEndsUnassigned() } finally { controller.destroy() }
    }

    private fun assertUsageHistoryEndsUnassigned() = onPersistenceWorker {
        val labels = ChronicleDb.getInstance(app).userQueueEntryData().getUserTimestamps().sortedBy { it.writeTimestamp }
        assertEquals(previousUser.stored, labels.first().user)
        assertEquals(DeviceUser.NOT_SET.stored, labels.last().user)
        val usage = shadowOf(app.getSystemService(UsageStatsManager::class.java))
        val times = listOf(labels.first().writeTimestamp + 1, labels.last().writeTimestamp + 1)
        times.forEach { timestamp -> usage.addEvent(ShadowUsageStatsManager.EventBuilder.buildEvent()
            .setPackage(app.packageName).setEventType(UsageEvents.Event.ACTIVITY_RESUMED)
            .setTimeStamp(timestamp).build()) }
        shadowOf(app.getSystemService(AppOpsManager::class.java)).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS, app.applicationInfo.uid, app.packageName,
            AppOpsManager.MODE_ALLOWED)
        shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        val users = labels.associateTo(TreeMap<Long, String>()) { it.writeTimestamp to it.user }
        val rows = UsageEventsChronicleSensor(app)
            .poll(times.first() - 1, times.last() + 1, users)!!
            .filterIsInstance<ExtractedUsageEvent>()
        assertEquals(listOf(previousUser.stored, ""), rows.map { it.user })
    }

    @Test
    fun backgroundStickyRestartDefersInsteadOfCrashing() {
        val controller = Robolectric.buildService(DeviceUnlockMonitoringService::class.java)
        val service = controller.get()
        shadowOf(service).setThrowInStartForeground(ForegroundServiceStartNotAllowedException("Test refusal"))
        try {
            controller.create().startCommand(0, 1)
            onPersistenceWorker { ResearchPersistenceGate.stop { assertTrue(UnlockMonitoringRuntimeStatus.isDeferred(app)) } }
            assertTrue(shadowOf(service).isStoppedBySelf)
            // Stops with its own start token, so a start Android queued since still runs and promotes.
            assertEquals(1, shadowOf(service).stopSelfResultId)
            assertTrue(monitoringReceivers().isEmpty())
        } finally { controller.destroy() }
    }

    @Test
    fun laterPromotionRefusalDefersAndUnregistersExistingReceivers() {
        val controller = startForReboot()
        val service = controller.get()
        try {
            assertEquals(4, monitoringReceivers().size)
            ServiceCompat.stopForeground(service, ServiceCompat.STOP_FOREGROUND_REMOVE)
            shadowOf(service).setThrowInStartForeground(SecurityException("Test permission refusal"))
            assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(null, 0, 2))
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertEquals(2, shadowOf(service).stopSelfResultId)
            onPersistenceWorker { ResearchPersistenceGate.stop { assertTrue(UnlockMonitoringRuntimeStatus.isDeferred(app)) } }
        } finally { controller.destroy() }
        assertTrue(monitoringReceivers().isEmpty())
    }

    /** A main-thread write queued behind busy work must not land after a later background write (the hint is the last outcome). */
    @Test
    fun deferredStatusWritesKeepCallOrderAcrossThreads() {
        val busy = CountDownLatch(1)
        ResearchPersistenceGate.executeAsync { check(busy.await(10, TimeUnit.SECONDS)) }
        UnlockMonitoringRuntimeStatus.markDeferred(app, true)
        onPersistenceWorker { UnlockMonitoringRuntimeStatus.markDeferred(app, false) }
        busy.countDown()
        onPersistenceWorker { ResearchPersistenceGate.stop { assertFalse(UnlockMonitoringRuntimeStatus.isDeferred(app)) } }
    }

    /**
     * Without user identification but with a device-state type on, the monitor keeps running for the device-state
     * receiver alone: no unlock receiver, no prompt, no reboot prompt.
     */
    private fun assertRunsOnlyForDeviceState(controller: ServiceController<DeviceUnlockMonitoringService>) {
        assertFalse(shadowOf(controller.get()).isStoppedBySelf)
        assertEquals(listOf(DeviceLifecycleReceiver::class.java), monitoringReceivers().map { it.broadcastReceiver.javaClass })
        assertEquals(0, identifyPrompts())
        assertTrue(shadowOf(app).broadcastIntents.none { it.action == app.getString(R.string.action_identify_after_reboot) })
    }

    /** With neither user identification nor a device-state type, the monitor stops itself and registers nothing. */
    private fun assertStopsWithoutReceivers(controller: ServiceController<DeviceUnlockMonitoringService>) {
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        assertTrue(monitoringReceivers().isEmpty())
        assertTrue(shadowOf(app).broadcastIntents.none { it.action == app.getString(R.string.action_identify_after_reboot) })
    }

    /** Registers the lifecycle receiver the way HardwareSensorService does while it runs for a sensor. */
    private fun registerLifecycleReceiver(): DeviceLifecycleReceiver =
        DeviceLifecycleReceiver().also { registerSystemBroadcastReceiver(app, it, deviceLifecycleIntentFilter()) }

    private fun monitoringReceivers() = shadowOf(app).registeredReceivers.filter {
        it.broadcastReceiver is UnlockDeviceReceiver ||
            it.broadcastReceiver is NotificationDismissedReceiver ||
            it.broadcastReceiver is DeviceLifecycleReceiver || it.broadcastReceiver is PowerSaveModeReceiver
    }

    private fun receiveUnlock() {
        val receiver = UnlockDeviceReceiver()
        registerSystemBroadcastReceiver(app, receiver, IntentFilter(Intent.ACTION_USER_PRESENT))
        try { unlockThroughRegisteredReceivers() } finally { app.unregisterReceiver(receiver) }
    }

    private fun startForReboot(): ServiceController<DeviceUnlockMonitoringService> {
        assertTrue(DeviceUnlockMonitoringService.startAuthorizedService(app, restartOnBoot = true))
        val intent = requireNotNull(shadowOf(app).nextStartedService)
        val controller = Robolectric.buildService(DeviceUnlockMonitoringService::class.java).create()
        try {
            startMonitoringCommand(controller.get(), intent, 1)
            if (onPersistenceWorker { userIdentificationMayRun(app) }) {
                awaitDashboardUi(attempts = 1000) { identifyPrompts() == 1 }
            }
            return controller
        } catch (error: Throwable) {
            controller.destroy()
            throw error
        }
    }
}
