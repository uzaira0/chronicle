package com.openlattice.chronicle

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.Configuration
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.WorkerWrapper
import com.openlattice.chronicle.audit.auditWorkerParameters
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.DistributionRestrictedRuntime
import com.openlattice.chronicle.collection.state.CollectionSettingsSyncWorker
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.receivers.lifecycle.BootRecoveryWorker
import com.openlattice.chronicle.receivers.lifecycle.StartOnBoot
import com.openlattice.chronicle.services.sync.ChronicleSyncWorker
import com.openlattice.chronicle.services.sync.CHRONICLE_SYNC_IMMEDIATE_WORK_NAME
import com.openlattice.chronicle.services.sync.triggerImmediateChronicleSync
import com.openlattice.chronicle.services.notifications.DeviceUnlockMonitoringService
import com.openlattice.chronicle.services.enrollment.ENROLLMENT_REFRESH_WORK_NAME
import com.openlattice.chronicle.services.enrollment.enqueueEnrollmentStatusRefresh
import com.openlattice.chronicle.services.upload.COMBINED_UPLOAD_IMMEDIATE_WORK_NAME
import com.openlattice.chronicle.services.upload.triggerImmediateUpload
import com.openlattice.chronicle.services.withdrawal.ParticipantWithdrawalManager
import com.openlattice.chronicle.services.withdrawal.WithdrawalStateStore
import com.openlattice.chronicle.ui.awaitDashboardUi
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.w3c.dom.Element

/**
 * Boot, app update and a manual clock change arrive as real broadcasts to the receiver the packaged manifest declares.
 * Each pilot schedule (an expected set written out in [EnrolledWorkBootTest.PILOT_PERIODIC_WORK], not read from
 * [EnrolledWork]) is live exactly once afterwards, at its cadence, however often the broadcasts repeat; the retired
 * split workers are gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, shadows = [EnrollmentTestStores.LifecycleModules::class])
class BootBroadcastWorkTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val boot = StartOnBoot()
    private val work get() = WorkManager.getInstance(context)
    private var schedulingTime = System.currentTimeMillis()
    private val scheduling = Configuration.Builder().setExecutor(Executor {}).setClock { schedulingTime }.build()

    @Before fun enroll() {
        onPersistenceWorker {
            AuditStores.install(context, enrolled = true)
            ResearchPersistenceGate.initialize(context)
        }
        // Robolectric never sees the app's manifest receivers (see mergedMainManifest), so the packaged declaration is
        // checked against the three broadcasts and then registered exactly as declared.
        val receivers = mergedMainManifest().getElementsByTagName("receiver")
        val declared = (0 until receivers.length).map { receivers.item(it) as Element }
            .single { it.getAttributeNS(ANDROID_NS, "name") == StartOnBoot::class.java.name }
        val actions = declared.getElementsByTagName("action").let { list ->
            (0 until list.length).map { (list.item(it) as Element).getAttributeNS(ANDROID_NS, "name") }
        }
        assertEquals(setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIME_CHANGED),
            actions.toSet())
        assertEquals("true", declared.getAttributeNS(ANDROID_NS, "enabled"))
        assertEquals("true", declared.getAttributeNS(ANDROID_NS, "exported"))
        val permissions = mergedMainManifest().getElementsByTagName("uses-permission")
        assertTrue((0 until permissions.length).any {
            (permissions.item(it) as Element).getAttributeNS(ANDROID_NS, "name") == "android.permission.RECEIVE_BOOT_COMPLETED"
        })
        context.registerReceiver(boot, IntentFilter().apply { actions.forEach(::addAction) },
            Context.RECEIVER_EXPORTED)
    }

    @After fun close() {
        context.unregisterReceiver(boot)
        work.cancelAllWork().result.get(10, TimeUnit.SECONDS)
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
        EnrollmentTestStores.db?.close()
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
    }

    private fun live(name: String) = work.getWorkInfosForUniqueWork(name).get(10, TimeUnit.SECONDS).filterNot { it.state.isFinished }

    private fun unlockMonitorStarts() = generateSequence { shadowOf(context as Application).nextStartedService }
        .filter { it.component?.className == DeviceUnlockMonitoringService::class.java.name }.toList()

    private fun deliver(action: String, expectedExpedited: Boolean = true) {
        context.sendBroadcast(Intent(action).setPackage(context.packageName))
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(checkNotNull(shadowOf(boot).originalPendingResult)).future.get(10, TimeUnit.SECONDS)
        val clockChanged = action == Intent.ACTION_TIME_CHANGED
        val recovery = live(if (clockChanged) BootRecoveryWorker.CLOCK_WORK_NAME else BootRecoveryWorker.WORK_NAME).single()
        onPersistenceWorker {
            val spec = WorkManagerImpl.getInstance(context).workDatabase.workSpecDao().getWorkSpec(recovery.id.toString())!!
            assertEquals(expectedExpedited, spec.expedited)
            assertEquals(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, spec.outOfQuotaPolicy)
            assertEquals(clockChanged, spec.input.getBoolean(BootRecoveryWorker.CLOCK_CHANGED, false))
            assertEquals(androidx.work.ListenableWorker.Result.success(),
                BootRecoveryWorker(context, auditWorkerParameters(inputData = spec.input)).doWork())
        }
    }

    private fun assertOneLiveScheduleEach() {
        for ((name, minutes) in EnrolledWorkBootTest.PILOT_PERIODIC_WORK) {
            val infos = live(name)
            assertEquals("exactly one live $name", 1, infos.size)
            val periodicity = checkNotNull(infos.single().periodicityInfo) { "$name is periodic" }
            assertEquals(name, TimeUnit.MINUTES.toMillis(minutes), periodicity.repeatIntervalMillis)
        }
        for (name in EnrolledWorkBootTest.RETIRED_SPLIT_WORK) assertEquals("retired $name", emptyList<WorkInfo>(), live(name))
    }

    @Test @Config(sdk = [31, 34])
    fun aBootBroadcastStartsUnlockMonitoringBeforeFinishing() {
        EnrollmentTestStores.leaveEnrollmentUnpublished(context)
        val startsAtFinish = CompletableFuture<List<Intent>>()
        context.sendBroadcast(Intent(Intent.ACTION_BOOT_COMPLETED).setPackage(context.packageName))
        shadowOf(Looper.getMainLooper()).idle()
        val finished = shadowOf(checkNotNull(shadowOf(boot).originalPendingResult)).future
        finished.addListener({
            startsAtFinish.complete(unlockMonitorStarts())
        }, { it.run() })

        assertEquals("unlock monitoring starts while the broadcast still holds its exemption", 1,
            startsAtFinish.get(10, TimeUnit.SECONDS).size)
        assertEquals(1, live(BootRecoveryWorker.WORK_NAME).size)
    }

    @Test @Config(sdk = [31, 34])
    fun anUpdateBroadcastFinishesWhileDatabaseInitializationIsBlocked() {
        EnrollmentTestStores.leaveEnrollmentUnpublished(context)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        ResearchPersistenceGate.executeAsync {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        var finished: java.util.concurrent.Future<*>? = null
        try {
            context.sendBroadcast(Intent(Intent.ACTION_MY_PACKAGE_REPLACED).setPackage(context.packageName))
            shadowOf(Looper.getMainLooper()).idle()
            finished = shadowOf(checkNotNull(shadowOf(boot).originalPendingResult)).future
            finished.get(1, TimeUnit.SECONDS)
            assertTrue("no unlock monitor before authorization settles", unlockMonitorStarts().isEmpty())
            assertEquals(1, live(BootRecoveryWorker.WORK_NAME).size)
        } finally {
            release.countDown()
            finished?.get(10, TimeUnit.SECONDS)
            onPersistenceWorker { ResearchPersistenceGate.initialize(context) }
        }
        onPersistenceWorker {
            assertEquals(androidx.work.ListenableWorker.Result.success(),
                BootRecoveryWorker(context, auditWorkerParameters()).doWork())
        }
        assertEquals("the worker still recovers unlock monitoring after initialization", 1, unlockMonitorStarts().size)
    }

    @Test @Config(sdk = [26, 30])
    fun preAndroid12BootRecoveryRunsWithoutAForegroundService() {
        deliver(Intent.ACTION_MY_PACKAGE_REPLACED, expectedExpedited = false)
        assertOneLiveScheduleEach()
    }

    @Test fun bootUpdateAndClockChangeLeaveOneLivePilotScheduleEach() {
        for (name in EnrolledWorkBootTest.RETIRED_SPLIT_WORK) {
            work.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<ChronicleSyncWorker>(15, TimeUnit.MINUTES).build()).result.get(10, TimeUnit.SECONDS)
        }
        deliver(Intent.ACTION_BOOT_COMPLETED)
        assertOneLiveScheduleEach()

        repeat(2) {
            deliver(Intent.ACTION_MY_PACKAGE_REPLACED)
            deliver(Intent.ACTION_BOOT_COMPLETED)
        }
        work.cancelUniqueWork(ENROLLMENT_REFRESH_WORK_NAME).result.get(10, TimeUnit.SECONDS)
        deliver(Intent.ACTION_TIME_CHANGED)
        assertEquals("a clock correction requests a fresh server clock", 1, live(ENROLLMENT_REFRESH_WORK_NAME).size)
        assertOneLiveScheduleEach()
    }

    /** An update installed over an enrollment whose schedules were lost (cleared app data for WorkManager) restores them. */
    @Test fun anAppUpdateAloneRestoresEverySchedule() {
        assertTrue(EnrolledWorkBootTest.PILOT_PERIODIC_WORK.keys.all { live(it).isEmpty() })
        deliver(Intent.ACTION_MY_PACKAGE_REPLACED)
        assertOneLiveScheduleEach()
    }

    @Test fun periodicUploadsRecoverWhenTheClockStepsBack() {
        val restoredTime = finishPeriodsTwoDaysAhead()
        deliver(Intent.ACTION_TIME_CHANGED)
        assertPeriodicWorkDueWithinOnePeriod(restoredTime)
    }

    @Test fun clockRollbackLetsTheNextAppOpenStartSyncWithinBackoff() {
        val started = AtomicBoolean(false)
        val config = Configuration.Builder().setClock { schedulingTime }.setWorkerFactory(object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): Worker {
                assertEquals(ChronicleSyncWorker::class.java.name, workerClassName)
                return object : Worker(appContext, workerParameters) {
                    override fun doWork(): Result {
                        started.set(true)
                        return Result.success()
                    }
                }
            }
        }).build()
        // Drive the exact WorkSpec via WorkerWrapper after checking what KEEP enqueued.
        val manager = workManagerRule.install(config) { app, cfg ->
            WorkManagerImpl(app, cfg) { _, _, _, _, _, _ -> emptyList() }
        }
        val dao = manager.workDatabase.workSpecDao()
        val restoredTime = schedulingTime
        val delayed = OneTimeWorkRequestBuilder<ChronicleSyncWorker>().setInitialDelay(3, TimeUnit.DAYS).build()
        work.enqueue(delayed).result.get(10, TimeUnit.SECONDS)
        triggerImmediateChronicleSync(context).result.get(10, TimeUnit.SECONDS)
        val original = live(CHRONICLE_SYNC_IMMEDIATE_WORK_NAME)
        val sync = original.single { ChronicleSyncWorker::class.java.name in it.tags }
        val sibling = original.first { it.id != sync.id }
        val id = sync.id.toString()
        schedulingTime += TimeUnit.HOURS.toMillis(26)
        val unrelated = OneTimeWorkRequestBuilder<ChronicleSyncWorker>().build()
        work.enqueue(unrelated).result.get(10, TimeUnit.SECONDS)
        onPersistenceWorker {
            dao.incrementWorkSpecRunAttemptCount(id)
            dao.setLastEnqueueTime(id, schedulingTime)
        }
        val backoff = onPersistenceWorker { checkNotNull(dao.getWorkSpec(id)).backoffDelayDuration }
        schedulingTime = restoredTime
        deliver(Intent.ACTION_TIME_CHANGED)
        assertEquals(WorkInfo.State.CANCELLED, work.getWorkInfoById(sibling.id).get(10, TimeUnit.SECONDS)?.state)

        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            awaitDashboardUi {
                activity.get().supportFragmentManager.findFragmentById(R.id.mainFragmentContainer) != null
            }
            val next = live(CHRONICLE_SYNC_IMMEDIATE_WORK_NAME).singleOrNull { ChronicleSyncWorker::class.java.name in it.tags }
                ?: error("The existing auxiliary member blocked KEEP after clock repair")
            assertTrue("The app-open sync must be due within its backoff after rollback",
                next.nextScheduleTimeMillis in restoredTime..(restoredTime + backoff))
            assertTrue("Opening the app created a new sync", next.id != sync.id)
            val spec = onPersistenceWorker { checkNotNull(dao.getWorkSpec(next.id.toString())) }
            val execution = WorkerWrapper.Builder(context, config, manager.workTaskExecutor, manager.processor,
                manager.workDatabase, spec, emptyList()).build().launch()
            awaitDashboardUi { execution.isDone }
            execution.get(10, TimeUnit.SECONDS)
            assertTrue("WorkManager started the replacement sync", started.get())
        } finally {
            activity.pause().stop().destroy()
        }
        assertEquals(WorkInfo.State.ENQUEUED, work.getWorkInfoById(unrelated.id).get(10, TimeUnit.SECONDS)?.state)
        assertEquals(WorkInfo.State.ENQUEUED, work.getWorkInfoById(delayed.id).get(10, TimeUnit.SECONDS)?.state)
    }

    @Test fun bootRecoversTheScheduleWhenTheRollbackBroadcastWasMissed() {
        val restoredTime = finishPeriodsTwoDaysAhead()
        deliver(Intent.ACTION_BOOT_COMPLETED)
        assertPeriodicWorkDueWithinOnePeriod(restoredTime)
    }

    @Test fun clockRollbackRecreatesANotEnrolledParticipantsPendingWithdrawal() {
        val manager = workManagerRule.install(scheduling)
        val restoredTime = schedulingTime
        schedulingTime += TimeUnit.HOURS.toMillis(26)
        val state = WithdrawalStateStore(context)
        val requestId = onPersistenceWorker {
            state.beginWithdrawal().also { ParticipantWithdrawalManager.resumePendingOnWorker(context) }
        }
        val name = ParticipantWithdrawalManager.WORK_NAME
        val stranded = live(name).single()
        onPersistenceWorker { manager.workDatabase.workSpecDao().incrementWorkSpecRunAttemptCount(stranded.id.toString()) }
        schedulingTime = restoredTime

        deliver(Intent.ACTION_TIME_CHANGED)

        val next = live(name).single()
        assertTrue("The pending withdrawal needs a new work record", next.id != stranded.id)
        assertEquals(restoredTime, next.nextScheduleTimeMillis)
        assertEquals(requestId, onPersistenceWorker { state.withdrawalRequestIdForRetry() })
    }

    @Test fun clockRollbackRecreatesTheImmediateEnrollmentRefresh() {
        workManagerRule.install(scheduling)
        val restoredTime = schedulingTime
        schedulingTime += TimeUnit.HOURS.toMillis(26)
        enqueueEnrollmentStatusRefresh(context)
        val stranded = live(ENROLLMENT_REFRESH_WORK_NAME).single()
        schedulingTime = restoredTime

        deliver(Intent.ACTION_TIME_CHANGED)

        val next = live(ENROLLMENT_REFRESH_WORK_NAME).single()
        assertTrue("Clock recovery needs to enqueue a new enrollment refresh after repair", next.id != stranded.id)
        assertEquals(restoredTime, next.nextScheduleTimeMillis)
    }

    @Test fun clockRollbackRecreatesDeferredBootSettingsAndUploadWork() {
        workManagerRule.install(scheduling)
        val restoredTime = schedulingTime
        schedulingTime += TimeUnit.HOURS.toMillis(26)
        work.enqueueUniqueWork(BootRecoveryWorker.WORK_NAME, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<BootRecoveryWorker>().build()).result.get(10, TimeUnit.SECONDS)
        CollectionSettingsSyncWorker.enqueueNow(context, ExistingWorkPolicy.KEEP)
        DistributionRestrictedRuntime.enqueueSensorSettingsRefresh(context, ExistingWorkPolicy.KEEP)
        triggerImmediateUpload(context)
        val names = listOf(BootRecoveryWorker.WORK_NAME, CollectionSettingsSyncWorker.ONESHOT_NAME, COMBINED_UPLOAD_IMMEDIATE_WORK_NAME) +
            if (BuildConfig.HAS_GOOGLE_SERVICES) listOf("sensor_settings_refresh") else emptyList()
        val stranded = names.associateWith { live(it).single().id }
        schedulingTime = restoredTime

        deliver(Intent.ACTION_TIME_CHANGED)

        for ((name, oldId) in stranded) {
            val next = live(name).singleOrNull() ?: error("Clock rollback lost the pending $name work")
            assertTrue(name, next.id != oldId)
            assertEquals(name, restoredTime, next.nextScheduleTimeMillis)
        }
    }

    @Test fun clockRollbackRecreatesThePendingDirectBootDrain() {
        assumeTrue(BuildConfig.HAS_GOOGLE_SERVICES)
        val manager = workManagerRule.install(scheduling)
        val restoredTime = schedulingTime
        schedulingTime += TimeUnit.HOURS.toMillis(26)
        DistributionRestrictedRuntime.drainDirectBootSamples(context)
        val name = "direct_boot_sample_drain"
        val stranded = live(name).single()
        onPersistenceWorker { manager.workDatabase.workSpecDao().incrementWorkSpecRunAttemptCount(stranded.id.toString()) }
        schedulingTime = restoredTime

        deliver(Intent.ACTION_TIME_CHANGED)

        val next = live(name).single()
        assertTrue("The direct-boot buffer needs a new drain work record", next.id != stranded.id)
        assertEquals(restoredTime, next.nextScheduleTimeMillis)
    }

    @Test fun appUpdateRecoversPeriodicUploadsStrandedByClockRollback() {
        val restoredTime = finishPeriodsTwoDaysAhead()
        deliver(Intent.ACTION_MY_PACKAGE_REPLACED)
        assertPeriodicWorkDueWithinOnePeriod(restoredTime)
    }

    @Test fun processStartupRecoversThePersistedScheduleAfterClockRollback() {
        val restoredTime = finishPeriodsTwoDaysAhead()
        workManagerRule.install(scheduling)
        assertTrue("WorkManager reopened its on-disk schedule", live("chronicle_sync").isNotEmpty())
        ResearchPersistenceGate.initializeAsync(context)
        val startupCompleted = CountDownLatch(1)
        ResearchPersistenceGate.executeAsync { startupCompleted.countDown() }
        assertTrue(startupCompleted.await(10, TimeUnit.SECONDS))
        assertPeriodicWorkDueWithinOnePeriod(restoredTime)
    }

    private fun finishPeriodsTwoDaysAhead(): Long {
        workManagerRule.install(scheduling)
        deliver(Intent.ACTION_BOOT_COMPLETED)
        val restoredTime = schedulingTime
        val steppedTime = restoredTime + TimeUnit.DAYS.toMillis(2)
        schedulingTime = steppedTime
        val before = periodicWork()
        deliver(Intent.ACTION_TIME_CHANGED)
        assertEquals(before.map { it.id }.toSet(), periodicWork().map { it.id }.toSet())
        val dao = WorkManagerImpl.getInstance(context).workDatabase.workSpecDao()
        onPersistenceWorker {
            before.forEach {
                // WorkerWrapper resets the period using the wall clock at the end of a run.
                dao.incrementPeriodCount(it.id.toString())
                dao.setLastEnqueueTime(it.id.toString(), steppedTime)
            }
        }
        schedulingTime = restoredTime
        assertTrue(periodicWork().all { it.nextScheduleTimeMillis >= steppedTime })
        return restoredTime
    }

    private fun periodicWork() = EnrolledWork.uniqueWorkNames().flatMap(::live).filter {
        it.periodicityInfo != null
    }

    private fun assertPeriodicWorkDueWithinOnePeriod(restoredTime: Long) {
        assertOneLiveScheduleEach()
        val periodic = periodicWork()
        assertTrue(periodic.size >= EnrolledWorkBootTest.PILOT_PERIODIC_WORK.size)
        for (info in periodic) {
            val deadline = restoredTime + checkNotNull(info.periodicityInfo).repeatIntervalMillis
            assertTrue("${info.tags} is due at ${info.nextScheduleTimeMillis}, after $deadline",
                info.nextScheduleTimeMillis <= deadline)
        }
    }
}
