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
import androidx.work.OutOfQuotaPolicy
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
        // UsageStats moves its stored history by each wall-clock step and takes a new reference at boot: record both
        // as they happen, so a step made after the last usage poll of a boot still moves the cursor in the next one.
        if (context != null) {
            // A failed write is read again at the next usage poll of this boot.
            try { UsageClockFrameTracker.of(context).observe() }
            catch (error: LocalStoreRecoveryRequiredException) { Log.e(TAG, "Unable to record the usage clock frame", error) }
        }
        // A manual clock change re-measures the server clock (ServerClock); a time zone change moves no instant.
        if (context != null && intent?.action == ACTION_TIME_CHANGED) {
            enqueueEnrollmentStatusRefresh(context.applicationContext)
            return
        }
        if (
            context == null ||
            intent == null ||
            (intent.action != ACTION_BOOT_COMPLETED && intent.action != ACTION_MY_PACKAGE_REPLACED)
        ) {
            Log.e(javaClass.canonicalName, "Unable to start Usage Service at Boot.")
            return
        }
        val request = OneTimeWorkRequestBuilder<BootRecoveryWorker>().apply {
            // Earlier Android releases emulate expedited work with a foreground service.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
        }.build()
        val pendingResult = goAsync()
        try {
            IO_EXECUTOR.execute {
                try {
                    WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                        BootRecoveryWorker.WORK_NAME, ExistingWorkPolicy.KEEP, request,
                    ).result.get()
                    if (ResearchPersistenceGate.awaitAuthorization(context.applicationContext, AUTHORIZATION_WAIT_MS)) {
                        DeviceUnlockMonitoringService.reconcile(context.applicationContext, restartOnBoot = true)
                    }
                } catch (error: Exception) {
                    Log.e(TAG, "Boot recovery scheduling unavailable; retrying locally", error)
                    ResearchPersistenceGate.initializeAsync(context.applicationContext)
                } finally {
                    pendingResult.finish()
                }
            }
        } catch (error: RejectedExecutionException) {
            pendingResult.finish()
            Log.e(javaClass.canonicalName, "Boot recovery executor rejected work", error)
        }
    }

    internal fun runBootTask(context: Context, finish: () -> Unit): Boolean =
        try {
            handleBoot(context)
            true
        } catch (error: Exception) {
            Log.e(TAG, "Boot initialization unavailable; retrying locally", error)
            ResearchPersistenceGate.initializeAsync(context)
            false
        } finally {
            finish()
        }

    private fun handleBoot(context: Context) {
        ResearchPersistenceGate.initialize(context)
        val settings = EnrollmentSettings(context)
        if (settings.isEnrolledOrThrow()) {
            restoreReminderAlarmsAsync(context)
            EnrolledWork.reconcile(context)
            // Device state at boot; later samples come with each sync and when Chronicle opens.
            DeviceStateSampler.record(context)
            // A reboot resets the server clock's anchor: re-measure now, not at the next periodic poll.
            enqueueEnrollmentStatusRefresh(context)
            CollectionLoopCoordinator(context).updateSensorService()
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
        if (StartOnBoot().runBootTask(applicationContext) {}) Result.success() else Result.retry()

    companion object {
        internal const val WORK_NAME = "boot_recovery"
    }
}
