package com.openlattice.chronicle.collection.device

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.openlattice.chronicle.collection.AndroidConnectivityStateEvent
import com.openlattice.chronicle.collection.AndroidDeviceSettingsEvent
import com.openlattice.chronicle.collection.AndroidInAppSection
import com.openlattice.chronicle.collection.AndroidNotificationEntry
import com.openlattice.chronicle.collection.AndroidSharedDeviceUseAnswer
import com.openlattice.chronicle.collection.AndroidSystemEvent
import com.openlattice.chronicle.collection.DistributionCollectionContributions
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.services.upload.DedicatedUploadBatch
import com.openlattice.chronicle.services.upload.DedicatedUploadSource
import com.openlattice.chronicle.services.upload.LocalUploadDiagnosticsStore
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.services.upload.UPLOAD_NETWORK_CONSTRAINT
import com.openlattice.chronicle.services.upload.UploadQueueSingleFlight
import com.openlattice.chronicle.services.upload.runEnrolledUpload
import com.openlattice.chronicle.services.upload.UploadWorker
import com.openlattice.chronicle.services.upload.exactActiveEnrollmentServerResolution
import com.openlattice.chronicle.services.upload.toAndroidInAppSection
import com.openlattice.chronicle.services.upload.toAndroidNotificationEntry
import com.openlattice.chronicle.services.upload.toAndroidSharedDeviceUseAnswer
import com.openlattice.chronicle.services.upload.toAndroidSystemEvent
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.utils.recoverCallFailure
import java.util.concurrent.TimeUnit

private val TAG = ExpansionUploadWorker::class.java.simpleName

internal const val EXPANSION_UPLOAD_WORK_NAME = "expansion_modules_upload"
internal const val INPUT_COLLECT_EXPANSION_BEFORE_UPLOAD = "collect_expansion_before_upload"
private const val EXPANSION_UPLOAD_INTERVAL_MIN = 15L
private const val EXPANSION_UPLOAD_MAX_ATTEMPTS = 5

/**
 * Periodic [Worker] that uploads the Connection Status, Settings History, System Events, In-App Sections,
 * Notifications and Shared Device Use queues plus streams contributed
 * by the non-Play research distribution.
 *
 * Mirrors [com.openlattice.chronicle.collection.audio.AudioUploadWorkerDelegate]: each stream is
 * uploaded to the active study server and its batch deleted only once it succeeds (endpoints are
 * idempotent via `ON CONFLICT DO NOTHING`).
 */
class ExpansionUploadWorker(context: Context, workerParameters: WorkerParameters) :
    Worker(context, workerParameters) {

    override fun doWork(): Result {
        return recoverCallFailure({
            if (inputData.getBoolean(INPUT_COLLECT_EXPANSION_BEFORE_UPLOAD, false)) {
                ResearchPersistenceGate.collectForCurrentOwner(applicationContext) {
                    collectExpansionSamples(applicationContext)
                }
            }
            runEnrolledUpload(applicationContext, TAG) {
                if (!UploadQueueSingleFlight.tryAcquire(EXPANSION_UPLOAD_WORK_NAME)) {
                    Log.i(TAG, "Expansion upload deferred because the queue is already being drained")
                    Result.retry()
                } else try {
                    val failures = ExpansionUploadWorkerDelegate(
                        applicationContext, ChronicleDb.getInstance(applicationContext), stopped = ::isStopped,
                    ).execute()
                    when {
                        failures == 0 -> Result.success()
                        runAttemptCount > EXPANSION_UPLOAD_MAX_ATTEMPTS -> Result.failure()
                        else -> Result.retry()
                    }
                } finally {
                    UploadQueueSingleFlight.release(EXPANSION_UPLOAD_WORK_NAME)
                }
            }
        }) { e ->
            Log.e(TAG, "Expansion upload worker failed", e)
            Result.failure()
        }
    }
}

class ExpansionUploadWorkerDelegate(
    internal val context: Context,
    internal val db: ChronicleDb,
    private val stopped: () -> Boolean = { false },
) {

    /** @return number of (stream, server) upload failures this run; `0` = everything succeeded. */
    fun execute(): Int {
        val destination = exactActiveEnrollmentServerResolution(context, db)
        val server = destination.server
        if (server == null) {
            LocalUploadDiagnosticsStore.of(context).record(
                LocalUploadModuleFamily.DEVICE_TELEMETRY,
                requireNotNull(destination.issue),
            )
            Log.w(TAG, "Active enrollment has no eligible server; retaining expansion samples")
            return 1
        }
        val servers = listOf(server)
        val streams = linkedMapOf<UploadQueueTable, () -> Int>()
        streams.putAll(DistributionCollectionContributions.uploadAdditionalStreams(this, servers))
        addDeviceStreams(streams, servers)
        addParticipantStreams(streams, servers)
        return streams.values.sumOf { it() }
    }

    /** Connection Status, Settings History and System Events, in that order. */
    private fun addDeviceStreams(streams: MutableMap<UploadQueueTable, () -> Int>, servers: List<UploadServerEntity>) {
        streams[UploadQueueTable.CONNECTIVITY_STATE] = {
            uploadStream(
                servers,
                source = DedicatedUploadSource(
                    elementType = AndroidConnectivityStateEvent::class.java,
                    getOldest = { db.connectivityStateSampleDao().getOldestForUpload(it) },
                    getByIds = { db.connectivityStateSampleDao().getByIds(it) },
                    idOf = { it.id },
                    toDto = { it.toAndroidConnectivityStateEvent() },
                    table = UploadQueueTable.CONNECTIVITY_STATE,
                    deleteByIds = { db.connectivityStateSampleDao().deleteByIds(it) },
                    plainUpload = { studyId, server, headers, body ->
                        UploadWorker.getChronicleStudyApi(server.url)
                            .uploadAndroidConnectivityStateData(studyId, server.participantId, headers, body)
                    },
                ),
            )
        }
        streams[UploadQueueTable.DEVICE_SETTINGS] = {
            uploadStream(
                servers,
                source = DedicatedUploadSource(
                    elementType = AndroidDeviceSettingsEvent::class.java,
                    getOldest = { db.deviceSettingsSampleDao().getOldestForUpload(it) },
                    getByIds = { db.deviceSettingsSampleDao().getByIds(it) },
                    idOf = { it.id },
                    toDto = { it.toAndroidDeviceSettingsEvent() },
                    table = UploadQueueTable.DEVICE_SETTINGS,
                    deleteByIds = { db.deviceSettingsSampleDao().deleteByIds(it) },
                    plainUpload = { studyId, server, headers, body ->
                        UploadWorker.getChronicleStudyApi(server.url)
                            .uploadAndroidDeviceSettingsData(studyId, server.participantId, headers, body)
                    },
                ),
            )
        }
        streams[UploadQueueTable.SYSTEM_EVENTS] = {
            uploadStream(servers, DedicatedUploadSource(
                elementType = AndroidSystemEvent::class.java,
                getOldest = { db.systemEventSampleDao().getOldestForUpload(it) },
                getByIds = { db.systemEventSampleDao().getByIds(it) },
                idOf = { it.id },
                toDto = { it.toAndroidSystemEvent() },
                table = UploadQueueTable.SYSTEM_EVENTS,
                deleteByIds = { db.systemEventSampleDao().deleteByIds(it) },
                plainUpload = { studyId, server, headers, body ->
                    UploadWorker.getChronicleStudyApi(server.url)
                        .uploadAndroidSystemEvents(studyId, server.participantId, headers, body)
                },
            ))
        }
    }

    /** In-App Sections, Notifications and Shared Device Use, in that order. */
    private fun addParticipantStreams(streams: MutableMap<UploadQueueTable, () -> Int>, servers: List<UploadServerEntity>) {
        streams[UploadQueueTable.IN_APP_SECTIONS] = {
            uploadStream(servers, DedicatedUploadSource(
                elementType = AndroidInAppSection::class.java,
                getOldest = { db.inAppSectionSampleDao().getOldestForUpload(it) },
                getByIds = { db.inAppSectionSampleDao().getByIds(it) },
                idOf = { it.id },
                toDto = { it.toAndroidInAppSection() },
                table = UploadQueueTable.IN_APP_SECTIONS,
                deleteByIds = { db.inAppSectionSampleDao().deleteByIds(it) },
                plainUpload = { studyId, server, headers, body ->
                    UploadWorker.getChronicleStudyApi(server.url)
                        .uploadAndroidInAppSections(studyId, server.participantId, headers, body)
                },
            ))
        }
        streams[UploadQueueTable.NOTIFICATIONS] = {
            uploadStream(servers, DedicatedUploadSource(
                elementType = AndroidNotificationEntry::class.java,
                getOldest = { db.notificationSampleDao().getOldestForUpload(it) },
                getByIds = { db.notificationSampleDao().getByIds(it) },
                idOf = { it.id },
                toDto = { it.toAndroidNotificationEntry() },
                table = UploadQueueTable.NOTIFICATIONS,
                deleteByIds = { db.notificationSampleDao().deleteByIds(it) },
                plainUpload = { studyId, server, headers, body ->
                    UploadWorker.getChronicleStudyApi(server.url)
                        .uploadAndroidNotifications(studyId, server.participantId, headers, body)
                },
            ))
        }
        streams[UploadQueueTable.SHARED_DEVICE_USE] = {
            uploadStream(servers, DedicatedUploadSource(
                elementType = AndroidSharedDeviceUseAnswer::class.java,
                getOldest = { db.sharedDeviceUseSampleDao().getOldestForUpload(it) },
                getByIds = { db.sharedDeviceUseSampleDao().getByIds(it) },
                idOf = { it.id },
                toDto = { it.toAndroidSharedDeviceUseAnswer() },
                table = UploadQueueTable.SHARED_DEVICE_USE,
                deleteByIds = { db.sharedDeviceUseSampleDao().deleteByIds(it) },
                plainUpload = { studyId, server, headers, body ->
                    UploadWorker.getChronicleStudyApi(server.url)
                        .uploadAndroidSharedDeviceUse(studyId, server.participantId, headers, body)
                },
            ))
        }
    }

    internal inline fun <reified T : Any, D : Any> uploadStream(
        servers: List<UploadServerEntity>, source: DedicatedUploadSource<T, D>,
    ): Int = DedicatedUploadBatch(context, db, servers.single(), source, T::class.java, stopped).execute()
}

/** Schedules the periodic [ExpansionUploadWorker]. Idempotent; constrained to run only with network. */
fun scheduleExpansionUploadWork(context: Context) {
    val workRequest = PeriodicWorkRequestBuilder<ExpansionUploadWorker>(
        EXPANSION_UPLOAD_INTERVAL_MIN,
        TimeUnit.MINUTES,
    )
        .setConstraints(UPLOAD_NETWORK_CONSTRAINT)
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
        .build()

    WorkManager.getInstance(context).enqueueUniquePeriodicWork(
        EXPANSION_UPLOAD_WORK_NAME,
        ExistingPeriodicWorkPolicy.UPDATE,
        workRequest,
    )
}
