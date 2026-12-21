package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.services.upload.backupDestination
import com.openlattice.chronicle.services.upload.pruneErasedSizeRetries
import com.openlattice.chronicle.services.upload.HostedBuild
import com.openlattice.chronicle.services.upload.ServerRelease
import com.openlattice.chronicle.services.upload.SilenceForm
import com.openlattice.chronicle.preferences.CURRENT_USER
import com.openlattice.chronicle.storage.checkLocalStoreWrite
import android.content.Context
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.DistributionActivityHealth
import com.openlattice.chronicle.collection.device.AndroidAppNetworkUsageSource
import com.openlattice.chronicle.collection.device.ExpansionPullSchedule
import com.openlattice.chronicle.preferences.EncryptedPrefsHelper
import com.openlattice.chronicle.sensors.LAST_USAGE_QUERY_TIMESTAMP
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.services.upload.PROCESS_EXIT_PREFS
import com.openlattice.chronicle.collection.sink.SensorSampleWriter
import com.openlattice.chronicle.services.notifications.eraseSurveyArtifacts
import com.openlattice.chronicle.services.lifecycle.eraseLifecycleObservations
import com.openlattice.chronicle.services.upload.clearAccessLossEpisodes
import com.openlattice.chronicle.services.usage.UsageOccurrenceIdentity
import com.openlattice.chronicle.services.usage.UsageWriteRetry
import com.openlattice.chronicle.collection.settings.SENSOR_SOURCES

/** Non-table state is part of the same replayable erasure as the module's Room queue. */
internal fun eraseModuleAuxiliaryState(context: Context, module: AndroidCollectionSource, queuesAlreadyCleared: Boolean = false) {
    val store = ChronicleDb.getInstance(context)
    if (!queuesAlreadyCleared) eraseModuleCopies(store, module)
    eraseLifecycleObservations(store, module)
    when (module) {
        AndroidCollectionSource.UPLOAD_DIAGNOSTICS -> {
            store.uploadServerDao().getConfiguredServer()?.let {
                val owner = it.backupDestination
                store.runInTransaction {
                    store.uploadDiagnosticDao().eraseEnrollment(it.studyId, it.participantId)
                    val sql = store.openHelper.writableDatabase
                    sql.execSQL("DELETE FROM release_span WHERE destination=?", arrayOf(owner))
                    sql.execSQL("DELETE FROM release_count WHERE destination=?", arrayOf(owner))
                    for (prefix in listOf("dropped", "deleted", "confirmed:dropped", "confirmed:deleted", "release-count")) {
                        sql.execSQL("DELETE FROM lifecycle_state WHERE key GLOB ?", arrayOf("$prefix:$owner:*"))
                    }
                }
                clearAccessLossEpisodes(context)
            }
        }
        AndroidCollectionSource.USAGE_EVENTS -> {
            val db = ChronicleDb.getInstance(context)
            db.runInTransaction {
                db.openHelper.writableDatabase.execSQL("DELETE FROM usage_poll_checkpoints")
                db.lifecycleStateDao().clearObservations(UsageOccurrenceIdentity.PREFIX, emptyList())
                db.lifecycleStateDao().clearObservations(UsageWriteRetry.PREFIX, emptyList())
            }
            checkLocalStoreWrite(EncryptedPrefsHelper.getEncryptedPrefs(context).edit().remove(LAST_USAGE_QUERY_TIMESTAMP).commit())
        }
        AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS -> {
            val db = ChronicleDb.getInstance(context)
            db.runInTransaction {
                db.uploadServerDao().getConfiguredServer()?.let { owner ->
                    UsageOccurrenceIdentity.forOwner(db.lifecycleStateDao(), owner,
                        ResearchErasureFence(context).generation(AndroidCollectionSource.USAGE_EVENTS))
                        .eraseWindows { it.includesActivityClass }
                }
            }
        }
        AndroidCollectionSource.USER_IDENTIFICATION -> {
            checkLocalStoreWrite(EncryptedPrefsHelper.getEncryptedPrefs(context).edit().remove(CURRENT_USER).commit())
        }
        AndroidCollectionSource.DEVICE_LIFECYCLE -> {
            listOf("chronicle_device_state", "chronicle_lifecycle_recorder").forEach {
                checkLocalStoreWrite(context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit())
            }
        }
        AndroidCollectionSource.SLEEP_SEGMENTS, AndroidCollectionSource.ACTIVITY_RECOGNITION ->
            DistributionActivityHealth.eraseActivityRegistration(context, module)
        AndroidCollectionSource.QUESTIONNAIRE -> eraseSurveyArtifacts(context)
        AndroidCollectionSource.APP_NETWORK_USAGE -> AndroidAppNetworkUsageSource.clearCheckpoint(context)
        AndroidCollectionSource.HEALTH_CONNECT -> DistributionActivityHealth.eraseHealthSource(context)
        else -> Unit
    }
}

/** Runs on acknowledged withdrawal or distribution purge, after the shared epoch has rotated. */
internal fun eraseResearchSourceState(context: Context, pendingCutoffKey: String? = null) {
    clearAccessLossEpisodes(context)
    ServerRelease.clear(context)
    HostedBuild.clear(context)
    StudyPhoneSettings.clear(context)
    SilenceForm.clear(context)
    CaptureRegistrationStatus.clear(context)
    val db = ChronicleDb.getInstance(context)
    if (pendingCutoffKey == null) db.lifecycleStateDao().clear()
    else db.openHelper.writableDatabase.execSQL("DELETE FROM lifecycle_state WHERE key<>?", arrayOf(pendingCutoffKey))
    SENSOR_SOURCES.forEach { module ->
        module.sensorType?.let { SensorSampleWriter.discardSensorSamples(
            it.name) }
    }
    AndroidAppNetworkUsageSource.clearCheckpoint(context)
    DistributionActivityHealth.eraseHealthSource(context)
    listOf(
        "chronicle_device_state",
        "chronicle_lifecycle_recorder",
        PROCESS_EXIT_PREFS,
    ).forEach {
        checkLocalStoreWrite(context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit())
        checkLocalStoreWrite(context.createDeviceProtectedStorageContext()
            .getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit())
    }
    checkLocalStoreWrite(ExpansionPullSchedule.erase(context))
    checkLocalStoreWrite(EncryptedPrefsHelper.getEncryptedPrefs(context).edit().remove(LAST_USAGE_QUERY_TIMESTAMP).commit())
    eraseSurveyArtifacts(context)
}

private fun eraseModuleCopies(store: ChronicleDb, module: AndroidCollectionSource) {
    store.runInTransaction {
        store.openHelper.writableDatabase.execSQL("""DELETE FROM backup_copy WHERE queueKey NOT GLOB 'ACK:*' AND item IN
            (SELECT item FROM backup_payload WHERE instr(sources,?)>0)""", arrayOf(",${module.id},"))
        if (module in sharedQueueModules) {
            eraseSharedQueueModule(store, module)
            eraseSharedQueueModuleQuarantine(store, module)
        }
        store.pruneErasedSizeRetries()
    }
}

private val sharedQueueModules = setOf(
    AndroidCollectionSource.USER_IDENTIFICATION, AndroidCollectionSource.DEVICE_SETTINGS,
    AndroidCollectionSource.BATTERY, AndroidCollectionSource.CONNECTIVITY,
)
