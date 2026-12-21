package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.collection.identification.OPEN_SHARED_DEVICE_SPAN_KEY
import android.content.Context
import com.openlattice.chronicle.collection.directboot.DirectBootStop
import androidx.annotation.WorkerThread
import androidx.work.WorkManager
import com.openlattice.chronicle.EnrolledWork
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.preferences.SecurePreferencesUnavailableException
import com.openlattice.chronicle.services.notifications.REMINDER_SCHEDULE_LOCK
import com.openlattice.chronicle.services.notifications.cancelReminderByRequestCode
import com.openlattice.chronicle.services.upload.backupDestination
import com.openlattice.chronicle.services.upload.recordDeletions
import com.openlattice.chronicle.services.upload.PROXY_PENDING
import com.openlattice.chronicle.services.upload.PROXY_SIZE
import com.openlattice.chronicle.services.upload.SERVER_SIZE
import com.openlattice.chronicle.services.upload.SERVER_DISCARDED_CAPTURE
import com.openlattice.chronicle.services.usage.UsageWriteRetry
import com.openlattice.chronicle.services.usage.UsageOccurrenceIdentity
import com.openlattice.chronicle.services.withdrawal.ParticipantWithdrawalManager
import com.openlattice.chronicle.services.withdrawal.WithdrawalState
import com.openlattice.chronicle.services.withdrawal.WithdrawalStateStore
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.utils.recoverLocalFailure

/**
 * Withdrawal, a standing decline of a required module and the dashboard's Mark not enrolled are one hard stop:
 * nothing queued uploads and nothing collects. Data already on the server stays.
 *
 * Each trigger first writes its own durable mark: the withdrawal state, the NOT_ENROLLED status, the declined
 * required module. [applies] reads those marks, and the upload gate refuses on them alone. [enforce] runs at the end
 * of every research stop, under its write side, so the queues are cleared before any upload is admitted again, and a
 * process death between the mark and the clear is finished by the next start, whose initialization is a stop.
 * The enrollment monitor and the settings sync keep running: they carry a re-enrollment, a re-acceptance and the
 * decline's acknowledgment to the server.
 */
internal object CollectionHardStop {
    /**
     * Every upload stream and the diagnostics queue, plus the queues [UploadQueueTable] does not list: user labels,
     * sensor dead letters, row evidence. Research holds are cleared separately for the stopped enrollment.
     */
    internal val QUEUES = UploadQueueTable.entries.filter { it != UploadQueueTable.QUARANTINE }.map { it.tableName } +
        listOf("userQueue", "sensor_sample_dead_letters", "upload_queue_evidence", "backup_copy", "backup_payload",
            "release_span", "release_count")

    /**
     * The [QUEUES] a capture window cannot judge: pending diagnostics and sensor dead letters.
     * Identity labels carry writeTimestamp; row evidence leaves with its row (the queues' delete triggers).
     */
    internal val UNTIMED_QUEUES = QUEUES - UploadQueueTable.entries.filter { it.uploaded }.mapTo(hashSetOf()) { it.tableName } -
        setOf("upload_queue_evidence", "userQueue", "backup_copy", "backup_payload", "release_span", "release_count")

    @WorkerThread
    fun applies(context: Context): Boolean =
        WithdrawalStateStore(context).stateOrThrow() != WithdrawalState.NONE ||
            EnrollmentSettings(context).getParticipationStatus() == ParticipationStatus.NOT_ENROLLED ||
            CollectionLoopStore.of(context).haltedByDeclinedRequired()

    /**
     * Caller holds the research stop. While the marks cannot be read (secure storage locked before the first unlock)
     * the upload gate fails closed on the same read, so the clear waits for the next stop instead of failing this one.
     */
    fun enforce(context: Context) {
        try {
            if (WithdrawalStateStore(context).stateOrThrow() != WithdrawalState.NONE) {
                clearQueues(ChronicleDb.getInstance(context), ResearchErasureFence(context))
            } else {
                if (!applies(context)) return
                // An unavailable owner is not proof of a terminal end. Keep the gate closed and retry.
                clearResumable(context)
            }
        } catch (_: SecurePreferencesUnavailableException) { return }
        ParticipantWithdrawalManager.enforceCollectionStopped(context)
        synchronized(REMINDER_SCHEDULE_LOCK) {
            EnrollmentSettings(context).getMobileReminderRequestCodes().forEach { cancelReminderByRequestCode(context, it) }
        }
        val work = WorkManager.getInstance(context)
        EnrolledWork.collectionWorkNames().forEach(work::cancelUniqueWork)
    }

    /**
     * Reschedules the work [enforce] cancelled once the stop that applied ([wasStopped]) no longer does.
     */
    fun resumeWorkIfLifted(context: Context, wasStopped: Boolean) {
        if (wasStopped && !applies(context)) EnrolledWork.reconcile(context)
    }

    /** Run before window filtering or module-specific erasure can consume the evidence. */
    fun clearResumable(context: Context): Boolean {
        if (WithdrawalStateStore(context).stateOrThrow() != WithdrawalState.NONE) return false
        val settings = EnrollmentSettings(context)
        if (settings.getParticipationStatus() != ParticipationStatus.NOT_ENROLLED &&
            !CollectionLoopStore.of(context).haltedByDeclinedRequired()) return false
        val db = ChronicleDb.getInstance(context)
        val owner = db.uploadServerDao().getConfiguredServer() ?: return false
        if (settings.getStudyId().toString() != owner.studyId || settings.getParticipantId() != owner.participantId ||
            !settings.hasConfiguredEnrollmentOrThrow()) return false
        val fence = ResearchErasureFence(context)
        DirectBootStop.retire(context, owner)
        countStopDeletions(db, owner) { counting ->
            val counts = if (counting) measure { db.stopCounts(owner, context = context) } else emptyMap()
            clearStopped(db, fence, owner)
            counts
        }
        DirectBootStop.finish(context, db, owner)
        return true
    }

    fun countStopDeletions(db: ChronicleDb, owner: UploadServerEntity, clear: (Boolean) -> Map<String, Int>) {
        // A failed Room write may poison its entire transaction. Retry only the privacy clear in
        // a fresh transaction, never roll back erasure solely because accounting was unavailable.
        try {
            db.runInTransaction {
                val counts = clear(true)
                if (counts.isNotEmpty()) measure {
                    db.recordDeletions(owner, counts.mapKeys { (source, _) -> source to "STOP" })
                }
            }
        } catch (_: CounterFailure) {
            android.util.Log.w("CollectionHardStop", "Deletion count unavailable during privacy clear")
            db.runInTransaction { clear(false) }
        }
    }

    /** Runs a count; a local failure or a count past Int's range fails the accounting only ([CounterFailure]). */
    fun <T> measure(block: () -> T): T = try {
        recoverLocalFailure(block) { failure -> throw CounterFailure(failure) }
    } catch (failure: ArithmeticException) {
        throw CounterFailure(failure)
    }

    private class CounterFailure(cause: Exception) : RuntimeException(cause)

    private fun clearStopped(db: ChronicleDb, fence: ResearchErasureFence, owner: UploadServerEntity) {
        val current = checkNotNull(db.uploadServerDao().getConfiguredServer())
        check(current.backupDestination == owner.backupDestination && current.enrollmentIdentity() == owner.enrollmentIdentity())
        val sql = db.openHelper.writableDatabase
        db.clearResumableCopies(owner)
        (UNTIMED_QUEUES + "userQueue").forEach { sql.execSQL("DELETE FROM `$it`") }
        db.lifecycleStateDao().delete(OPEN_SHARED_DEVICE_SPAN_KEY)
        sql.execSQL("DELETE FROM lifecycle_state WHERE key GLOB ?", arrayOf("size:*:${owner.backupDestination}:*"))
        db.lifecycleStateDao().clearObservations(UsageWriteRetry.PREFIX, emptyList())
        UsageOccurrenceIdentity.forOwner(db.lifecycleStateDao(), owner, fence.generation(AndroidCollectionSource.USAGE_EVENTS))
            .eraseWindows()
    }

    internal fun clearQueues(db: ChronicleDb, fence: ResearchErasureFence, queues: List<String> = QUEUES) = db.runInTransaction {
        val sql = db.openHelper.writableDatabase
        val server = db.uploadServerDao().getConfiguredServer()
        queues.forEach { table ->
            when (table) {
                "backup_payload" -> Unit // The last-copy trigger owns deletion of shared bytes.
                "backup_copy", "release_count", "release_span" -> server?.let {
                    sql.execSQL("DELETE FROM `$table` WHERE destination=?", arrayOf(it.backupDestination))
                }
                else -> sql.execSQL("DELETE FROM `$table`")
            }
        }
        if ("release_count" in queues) {
            sql.execSQL("DELETE FROM lifecycle_state WHERE key GLOB 'dropped:*' OR key GLOB 'confirmed:dropped:*'")
            sql.execSQL("DELETE FROM lifecycle_state WHERE key GLOB 'deleted:*' OR key GLOB 'confirmed:deleted:*'")
        }
        if ("upload_queue_evidence" in queues) sql.execSQL("DELETE FROM lifecycle_state WHERE key GLOB 'size:*'")
        if ("userQueue" in queues) db.lifecycleStateDao().delete(OPEN_SHARED_DEVICE_SPAN_KEY)
        if ("backup_copy" in queues) {
            db.lifecycleStateDao().clearObservations(UsageWriteRetry.PREFIX, emptyList())
        }
        db.uploadServerDao().getConfiguredServer()?.let { owner ->
            UsageOccurrenceIdentity.forOwner(db.lifecycleStateDao(), owner, fence.generation(AndroidCollectionSource.USAGE_EVENTS))
                .eraseWindows()
            if (queues == UNTIMED_QUEUES) {
                // A missed historical stop has no reliable cause. Preserve unresolved consent evidence.
                sql.execSQL("""DELETE FROM local_data_quarantine WHERE studyId=? AND participantId=? AND randomDeviceId=?
                    AND $stopHolds AND NOT ${heldEvidence(UploadQueueTable.QUARANTINE, "local_data_quarantine.id")}""",
                    arrayOf(owner.studyId, owner.participantId, owner.sourceRandomDeviceId))
            } else {
                db.localDataQuarantineDao().eraseCaptureHolds(owner.studyId, owner.participantId, owner.sourceRandomDeviceId,
                    listOf(SERVER_DISCARDED_CAPTURE, AMBIGUOUS_CAPTURE_CLOCK, SERVER_SIZE, PROXY_SIZE, PROXY_PENDING))
            }
        }
    }
}
