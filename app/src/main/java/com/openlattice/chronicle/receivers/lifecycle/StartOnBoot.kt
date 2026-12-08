package com.openlattice.chronicle.receivers.lifecycle

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.Intent.ACTION_BOOT_COMPLETED
import android.content.Intent.ACTION_MY_PACKAGE_REPLACED
import android.content.Intent.ACTION_TIME_CHANGED
import android.os.Build
import android.util.Log
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.OutOfQuotaPolicy
import androidx.work.workDataOf
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.WorkManager
import com.openlattice.chronicle.EnrolledWork
import com.openlattice.chronicle.collection.state.CollectionLoopCoordinator
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.collection.DistributionRestrictedRuntime
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.services.enrollment.enqueueEnrollmentStatusRefresh
import com.openlattice.chronicle.services.notifications.restoreReminderAlarmsAsync
import com.openlattice.chronicle.services.lifecycle.DeviceStateSampler
import com.openlattice.chronicle.services.notifications.DeviceUnlockMonitoringService
import com.openlattice.chronicle.time.UsageClockFrameTracker
import com.openlattice.chronicle.storage.LocalStoreRecoveryRequiredException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

val TAG = StartOnBoot::class.java.simpleName
class StartOnBoot : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        context?.let(::observeClockFrame)
        val action = intent?.action
        val clockChanged = action == ACTION_TIME_CHANGED
        val bootOrUpdate = action == ACTION_BOOT_COMPLETED || action == ACTION_MY_PACKAGE_REPLACED
        if (context == null || (!clockChanged && !bootOrUpdate)) {
            Log.e(javaClass.canonicalName, "Unable to start Usage Service at Boot.")
            return
        }
        val pendingResult = goAsync()
        try {
            IO_EXECUTOR.execute {
                try {
                    val app = context.applicationContext
                    BootRecoveryWorker.enqueue(app, clockChanged).result.get()
                    if (!clockChanged && ResearchPersistenceGate.awaitAuthorization(app, AUTHORIZATION_WAIT_MS)) {
                        DeviceUnlockMonitoringService.reconcile(app, restartOnBoot = true)
                    }
                } catch (error: Exception) {
                    Log.e(TAG, "Lifecycle recovery scheduling unavailable; retrying locally", error)
                    ResearchPersistenceGate.initializeAsync(context.applicationContext)
                } finally {
                    pendingResult.finish()
                }
            }
        } catch (error: RejectedExecutionException) {
            pendingResult.finish()
            Log.e(javaClass.canonicalName, "Lifecycle recovery executor rejected work", error)
        }
    }

    /** Keep the clock reference across a boot even if the last usage poll missed a clock step. */
    private fun observeClockFrame(context: Context) {
        // A failed write is read again at the next usage poll of this boot.
        try { UsageClockFrameTracker.of(context).observe() }
        catch (error: LocalStoreRecoveryRequiredException) { Log.e(TAG, "Unable to record the usage clock frame", error) }
    }

    internal fun runBootTask(context: Context, clockChanged: Boolean = false, finish: () -> Unit): Boolean =
        try {
            handleRecovery(context, clockChanged)
            true
        } catch (error: Exception) {
            Log.e(TAG, "Boot initialization unavailable; retrying locally", error)
            ResearchPersistenceGate.initializeAsync(context)
            false
        } finally {
            finish()
        }

    private fun handleRecovery(context: Context, clockChanged: Boolean) {
        ResearchPersistenceGate.initialize(context)
        val settings = EnrollmentSettings(context)
        val enrolled = settings.isEnrolledOrThrow()
        if (!enrolled) EnrolledWork.repairWorkAfterClockChange(context)
        if (clockChanged) {
            // Time zone changes do not move the wall clock.
            if (enrolled) EnrolledWork.reconcile(context, refreshSettings = false, repairClock = true)
            enqueueEnrollmentStatusRefresh(context)
            return
        }
        if (enrolled) {
            restoreReminderAlarmsAsync(context)
            EnrolledWork.reconcile(context, repairClock = true)
            // Device state at boot; later samples come with each sync and when Chronicle opens.
            DeviceStateSampler.record(context)
            // A reboot resets the server clock's anchor: re-measure now, not at the next periodic poll.
            enqueueEnrollmentStatusRefresh(context)
            CollectionLoopCoordinator(context).collectorRuntime.updateSensorService()
        }
        if (BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS &&
            settings.getParticipationStatus() == ParticipationStatus.ENROLLED) {
            DistributionRestrictedRuntime.drainDirectBootSamples(context)
        }
        // Boot may start the unlock monitor (user identification only); a paused study keeps it for a background resume.
        DeviceUnlockMonitoringService.reconcile(context, restartOnBoot = true)
    }

    private companion object {
        // Keep the service start inside the broadcast exemption without waiting across a database migration.
        const val AUTHORIZATION_WAIT_MS = 500L
        val IO_EXECUTOR = Executors.newSingleThreadExecutor()
    }
}

/** A durable job owns database open and migration independently of the broadcast. */
class BootRecoveryWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result =
        if (StartOnBoot().runBootTask(applicationContext, inputData.getBoolean(CLOCK_CHANGED, false)) {}) {
            Result.success()
        } else {
            Result.retry()
        }

    companion object {
        internal const val WORK_NAME = "boot_recovery"
        internal const val CLOCK_WORK_NAME = "clock_recovery"
        internal const val CLOCK_CHANGED = "clock_changed"

        internal fun enqueue(
            context: Context,
            clockChanged: Boolean,
            policy: ExistingWorkPolicy = if (clockChanged) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
        ): Operation {
            val request = OneTimeWorkRequestBuilder<BootRecoveryWorker>().apply {
                setInputData(workDataOf(CLOCK_CHANGED to clockChanged))
                // Earlier Android releases emulate expedited work with a foreground service.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                }
            }.build()
            return WorkManager.getInstance(context).enqueueUniqueWork(if (clockChanged) CLOCK_WORK_NAME else WORK_NAME, policy, request)
        }
    }
}
