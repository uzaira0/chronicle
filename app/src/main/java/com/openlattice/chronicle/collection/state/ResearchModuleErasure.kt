package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.services.upload.ServerRelease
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
import com.openlattice.chronicle.collection.settings.SENSOR_SOURCES

/** Non-table state is part of the same replayable erasure as the module's Room queue. */
internal fun eraseModuleAuxiliaryState(context: Context, module: AndroidCollectionSource) {
    when (module) {
        AndroidCollectionSource.USAGE_EVENTS -> {
            val db = ChronicleDb.getInstance(context)
            db.runInTransaction {
                db.openHelper.writableDatabase.execSQL("DELETE FROM usage_poll_checkpoints")
                db.lifecycleStateDao().clearObservations(UsageOccurrenceIdentity.PREFIX, emptyList())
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
            val db = ChronicleDb.getInstance(context)
            db.runInTransaction {
                eraseSharedQueueModule(db, module)
                eraseSharedQueueModuleQuarantine(db, module)
            }
        }
        AndroidCollectionSource.DEVICE_LIFECYCLE -> {
            eraseLifecycleObservations(ChronicleDb.getInstance(context))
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
internal fun eraseResearchSourceState(context: Context) {
    clearAccessLossEpisodes(context)
    ServerRelease.clear(context)
    CaptureRegistrationStatus.clear(context)
    ChronicleDb.getInstance(context).lifecycleStateDao().clear()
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
