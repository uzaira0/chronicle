package com.openlattice.chronicle.services.upload

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.openlattice.chronicle.EnrolledWork
import com.openlattice.chronicle.services.notifications.DeviceUnlockMonitoringService
import com.openlattice.chronicle.services.notifications.SharedDevicePromptOutcomes
import com.openlattice.chronicle.services.notifications.retireUsageReminders
import com.openlattice.chronicle.api.deviceModelHeaderValue
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.security.CallDeadline
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.time.ServerClock
import com.openlattice.chronicle.utils.recoverCallFailure
import com.openlattice.chronicle.utils.recoverLocalFailure
import java.net.HttpURLConnection
import java.util.UUID

/**
 * The participant's answer to whether anyone else uses the phone. The enrollment answer goes out with the enrollment
 * (AndroidDevice.sharedDevice); a later change in Settings is saved as pending and sent through
 * POST .../participant/{participantId}/device-sharing ([send]), retried until accepted or permanently refused.
 */
object DeviceSharingReporter {
    private const val TAG = "DeviceSharingReporter"

    internal fun ownerKey(context: Context): String? =
        exactActiveEnrollmentServer(context, ChronicleDb.getInstance(context))?.let(ResearchErasureFence::enrollmentKey)

    /** A delayed Settings write must still belong to the enrollment displayed at the tap. */
    internal fun save(context: Context, shared: Boolean, owner: String?, atMillis: Long? = null) {
        val evidence = ServerClock.of(context).captureTimeEvidenceAt(SystemClock.elapsedRealtime())
        val time = atMillis ?: evidence?.serverTimes?.let { it.first + (it.last - it.first) / 2 }
            ?: ServerClock.nowMillis(context)
        ResearchPersistenceGate.withReadLease {
            check(owner != null && ownerKey(context) == owner &&
                ResearchPersistenceGate.isActiveEnrollment(context)) { "Sharing answer is no longer authorized" }
            val app = context.applicationContext
            EnrollmentSettings(app).setSharedDevice(shared, time, evidence)
            if (!shared) {
                SharedDevicePromptOutcomes.of(app).retire()
                DeviceUnlockMonitoringService.resetObservedUser(app)
                retireUsageReminders(app)
            }
            DeviceUnlockMonitoringService.reconcile(app)
            EnrolledWork.rescheduleNotifications(app)
        }
    }

    /** A slow connection must not hold up subsequent Settings saves. The sync worker retries with its usual budget. */
    internal fun sendFromSettings(context: Context): Boolean = CallDeadline.within(3_000L) { send(context) }

    /** The sync worker and Settings can both send. Stop at the first temporary refusal to keep the history in order. */
    @Synchronized
    fun send(context: Context): Boolean {
        val appContext = context.applicationContext
        val settings = EnrollmentSettings(appContext)
        val pending = ResearchPersistenceGate.withReadLease { settings.pendingSharingAnswers() }
        if (pending.isEmpty()) return true
        return pending.all { answer ->
            ResearchPersistenceGate.withReadLease {
                if (settings.pendingSharingAnswers().firstOrNull() != answer) return@withReadLease false
                val server = exactActiveEnrollmentServer(appContext, ChronicleDb.getInstance(appContext))
                    ?: return@withReadLease false
                sendParticipantAnswer(TAG, send = {
                    UploadWorker.getChronicleStudyApi(server.url).recordDeviceSharing(
                        UUID.fromString(server.studyId), server.participantId, server.sourceRandomDeviceId, server.apiKey,
                        deviceModelHeaderValue(), answer,
                    )
                }) { settings.markSharedDeviceSent(answer) }
            }
        }
    }
}

/** Each request contains one answer. Only a refusal of that answer ends its retries. In particular, a
 * SERVER_UPDATE_REQUIRED 400, an enrollment failure and a proxy's uncoded conflict leave it pending. */
internal fun sendParticipantAnswer(
    tag: String,
    silenceForm: Boolean = false,
    send: () -> Unit,
    clearPending: () -> Unit,
): Boolean = recoverLocalFailure({
    val settled = recoverCallFailure({
        send()
        true
    }) { error ->
        val refused = when (uploadHttpStatus(error)) {
            HttpURLConnection.HTTP_BAD_REQUEST -> serverErrorCode(error) == UploadLimits.UPLOAD_ROW_REJECTED_CODE
            HttpURLConnection.HTTP_CONFLICT -> silenceForm && serverErrorCode(error) == "SILENCE_FORM_DISABLED"
            else -> false
        }
        if (refused) Log.w(tag, "Server permanently refused the answer")
        else Log.w(tag, "Answer not sent yet: ${error.javaClass.simpleName}")
        refused
    }
    if (settled) clearPending()
    settled
}) { error ->
    Log.w(tag, "Could not settle pending answer: ${error.javaClass.simpleName}")
    false
}
