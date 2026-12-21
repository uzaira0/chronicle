package com.openlattice.chronicle.services.upload

import android.content.Context
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.collection.DistributionCollectionContributions
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UploadServerEntity
import java.time.LocalDate

data class PendingUploadCounts(
    val usageAndLifecycle: Int,
    val sensorSamples: Int,
    val batterySamples: Int,
    val auxiliary: AuxiliaryPendingUploadCounts,
    /** Local label history used while producing usage rows; it is not itself uploaded. */
    val localParticipantLabels: Int,
) {
    val total: Long
        get() = usageAndLifecycle.toLong() + sensorSamples + batterySamples + auxiliary.total
}

/** Counts for every Room table drained by the three auxiliary upload workers. */
data class AuxiliaryPendingUploadCounts(
    val connectivityState: Int,
    val appNetworkUsage: Int,
    val deviceSettings: Int,
    val restricted: RestrictedPendingUploadCounts? = null,
    val systemEvents: Int = 0,
    val inAppSections: Int = 0,
    val notifications: Int = 0,
    val sharedDeviceUse: Int = 0,
) {
    val total: Long
        get() = connectivityState.toLong() + appNetworkUsage + deviceSettings + systemEvents + inAppSections +
            notifications + sharedDeviceUse + (restricted?.total ?: 0L)
}

/** Research-only queue counts; unreachable and R8-removed from the Play artifact. */
data class RestrictedPendingUploadCounts(
    val interactionEvents: Int,
    val audioActivity: Int,
    val audioContent: Int,
    val notificationActivity: Int,
    val sleep: Int,
    val activityRecognition: Int,
    val healthMetrics: Int,
) {
    val total: Long
        get() = interactionEvents.toLong() + audioActivity + audioContent + notificationActivity +
            sleep + activityRecognition + healthMetrics
}

data class UploadSuccessCounts(
    val usageAndLifecycle: Int,
    val sensorSamples: Int,
    val batterySamples: Int,
)

data class UploadFailureCounts(
    val usageAttempts: Int,
    val sensorAttempts: Int,
    val batteryAttempts: Int,
)

object PendingUploadCounter {
    fun snapshot(db: ChronicleDb): PendingUploadCounts =
        PendingUploadCounts(
            usageAndLifecycle = db.queueEntryData().getSize(),
            sensorSamples = db.sensorSampleDao().count(),
            batterySamples = db.batterySampleDao().count(),
            auxiliary = AuxiliaryPendingUploadCounts(
                connectivityState = db.connectivityStateSampleDao().count(),
                appNetworkUsage = if (BuildConfig.HAS_APP_NETWORK_USAGE) {
                    db.appNetworkUsageSampleDao().count()
                } else {
                    0
                },
                deviceSettings = db.deviceSettingsSampleDao().count(),
                restricted = DistributionCollectionContributions.pendingUploadCounts(db),
                systemEvents = db.systemEventSampleDao().count(),
                inAppSections = db.inAppSectionSampleDao().count(),
                notifications = db.notificationSampleDao().count(),
                sharedDeviceUse = db.sharedDeviceUseSampleDao().count(),
            ),
            localParticipantLabels = db.userQueueEntryData().count(),
        )

    fun uploadedToday(context: Context, date: LocalDate = LocalDate.now()): UploadTodaySummary =
        ChronicleDb.getInstance(context.applicationContext).let { db ->
            val server = exactActiveEnrollmentServer(context, db)
            uploadedToday(db, server, date)
        }

    /** The same enrollment can resume, so its deletion total stays visible after a restart. */
    internal fun deletedAtStop(context: Context, db: ChronicleDb): Long {
        // A disabled upload destination still owns its local history.
        fun destination() = EnrollmentSettings(context.applicationContext)
            .configuredEnrollment(strictStorage = true)?.backupDestination
        val owner = destination() ?: return 0L
        val count = db.openHelper.readableDatabase.query(
            "SELECT COALESCE(SUM(CAST(value AS INTEGER)), 0) FROM lifecycle_state WHERE key GLOB ?",
            arrayOf("deleted:$owner:*:*:STOP"),
        ).use { rows ->
            check(rows.moveToFirst())
            rows.getLong(0)
        }
        return if (destination() == owner) count else 0L
    }

    internal fun heldCaptures(context: Context): Map<String, Int> {
        val db = ChronicleDb.getInstance(context.applicationContext)
        val server = exactActiveEnrollmentServer(context, db) ?: return emptyMap()
        if (!ResearchPersistenceGate.canReadHeldCaptures(context, server)) return emptyMap()
        val counts = heldCaptureCounts(db, server)
        return counts.takeIf { ResearchPersistenceGate.canReadHeldCaptures(context, server) }.orEmpty()
    }

    private fun uploadedToday(db: ChronicleDb, server: UploadServerEntity?, date: LocalDate): UploadTodaySummary {
        val serverId = server?.id ?: -1L
        val epoch = server?.let { "${it.id}:${it.createdAt}" }.orEmpty()
        val day = date.toString()
        val stats = db.uploadStatsDao()
        return UploadTodaySummary(
            succeededToday = UploadSuccessCounts(
                usageAndLifecycle = stats.usageUploadedOn(day, serverId, epoch),
                sensorSamples = stats.sensorUploadedOn(day, serverId, epoch),
                batterySamples = stats.batteryUploadedOn(day, serverId, epoch),
            ),
            failedToday = UploadFailureCounts(
                usageAttempts = stats.usageFailuresOn(day, serverId, epoch),
                sensorAttempts = stats.sensorFailuresOn(day, serverId, epoch),
                batteryAttempts = stats.batteryFailuresOn(day, serverId, epoch),
            ),
        )
    }
}

data class UploadTodaySummary(
    val succeededToday: UploadSuccessCounts,
    val failedToday: UploadFailureCounts,
)
