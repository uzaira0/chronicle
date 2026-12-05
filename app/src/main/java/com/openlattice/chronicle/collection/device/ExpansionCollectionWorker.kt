package com.openlattice.chronicle.collection.device

import android.content.Context
import android.util.Log
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.BackoffPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.DistributionCollectionContributions
import com.openlattice.chronicle.collection.core.ModuleResult
import java.util.concurrent.TimeUnit

private val TAG = ExpansionCollectionWorker::class.java.simpleName

const val EXPANSION_COLLECTION_WORK_NAME = "expansion_modules_collection"
private const val EXPANSION_COLLECTION_INTERVAL_MIN = 15L

/**
 * Periodic [Worker] driving the sensing-expansion collection modules. Each run:
 *  - takes one pull sample from android_connectivity and android_device_settings, plus any modules contributed
 *    by the non-Play research distribution (each module self-enforces enrollment + per-module
 *    consent and never throws);
 *  - ensures Play Services registration for the push sources android_sleep_segments / android_activity_recognition matches
 *    current consent (idempotent — registers consented, removes declined).
 *
 * Gated modules skip; failed reads/writes retry locally with WorkManager's backoff.
 */
class ExpansionCollectionWorker(context: Context, workerParameters: WorkerParameters) :
    Worker(context, workerParameters) {

    override fun doWork(): Result {
        // Periodic path: honor each module's per-module collection interval via a last-run gate.
        return if (collectExpansionSamples(applicationContext, ExpansionPullSchedule(applicationContext))) Result.success()
        else Result.retry()
    }
}

/**
 * Takes one pull sample from each pull module and refreshes push-module registration. Shared with
 * immediate/combined sync so "upload now" reflects fresh state instead of waiting for the periodic
 * window. Never throws.
 *
 * When [schedule] is non-null (the periodic worker path) each module's per-module collection
 * interval is enforced: a module is sampled only when due, and a successful sample resets its
 * interval clock. When [schedule] is null (immediate "upload now") every module samples.
 */
fun collectExpansionSamples(context: Context, schedule: ExpansionPullSchedule? = null): Boolean {
    val appContext = context.applicationContext
    val now = System.currentTimeMillis()
    val connectivity = pullExpansionModule(AndroidCollectionSource.CONNECTIVITY, schedule, now) { ConnectivityStateModuleHolder.get(
        appContext).sample() }
    val settings = pullExpansionModule(AndroidCollectionSource.DEVICE_SETTINGS, schedule, now) { DeviceSettingsModuleHolder.get(appContext).sample() }
    val additional = DistributionCollectionContributions.collectAdditionalSamples(appContext, schedule, now)
    return connectivity && settings && additional
}

internal inline fun pullExpansionModule(
    moduleId: AndroidCollectionSource,
    schedule: ExpansionPullSchedule?,
    nowMs: Long,
    block: () -> ModuleResult,
): Boolean {
    if (schedule != null && !schedule.isDue(moduleId, nowMs)) {
        Log.d(TAG, "${moduleId.id} not due yet (interval ${schedule.intervalSeconds(moduleId)}s); skipping")
        return true
    }
    return try {
        val result = block()
        when (result) {
            is ModuleResult.Failed -> Log.w(TAG, "${moduleId.id} sample failed: ${result.redactedMessage}")
            // Only a successful sample resets the interval clock — a gated-off / unavailable module
            // stays due so it collects promptly the moment it becomes collectable.
            is ModuleResult.Ok -> schedule?.markRan(moduleId, nowMs)
            else -> Unit
        }
        result !is ModuleResult.Failed && result !is ModuleResult.Retry
    } catch (e: Exception) {
        // sample() does not throw by contract; defence-in-depth so one module can't crash the run.
        Log.w(TAG, "${moduleId.id} collection threw unexpectedly", e)
        false
    }
}

/** Schedules the periodic [ExpansionCollectionWorker]. Idempotent via UPDATE. */
fun scheduleExpansionCollectionWork(context: Context) {
    val workRequest = PeriodicWorkRequestBuilder<ExpansionCollectionWorker>(
        EXPANSION_COLLECTION_INTERVAL_MIN,
        TimeUnit.MINUTES,
    ).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build()

    WorkManager.getInstance(context).enqueueUniquePeriodicWork(
        EXPANSION_COLLECTION_WORK_NAME,
        ExistingPeriodicWorkPolicy.UPDATE,
        workRequest,
    )
}
