@file:Suppress("UNNECESSARY_LATEINIT")

package com.openlattice.chronicle.preferences

import com.openlattice.chronicle.storage.checkLocalStoreWrite
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.annotation.WorkerThread
import com.openlattice.chronicle.R
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.study.DeviceSharingAnswer
import com.openlattice.chronicle.sources.AndroidDevice
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.CaptureClockEvidence
import com.openlattice.chronicle.storage.hasDeviceCredential
import com.openlattice.chronicle.storage.UserQueueEntry
import com.openlattice.chronicle.storage.currentUserOr
import com.openlattice.chronicle.storage.UserStorageQueue
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.LocalStoreRecoveryReason
import com.openlattice.chronicle.storage.LocalStoreRecoveryRequiredException
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.CollectionLoopStore
import com.openlattice.chronicle.constants.PARTICIPANT_ID as ENROLLMENT_PARTICIPANT_ID
import com.openlattice.chronicle.constants.STUDY_ID as ENROLLMENT_STUDY_ID
import com.openlattice.chronicle.services.notifications.eraseSurveyArtifacts
import com.openlattice.chronicle.services.upload.LocalUploadDiagnosticsStore
import com.openlattice.chronicle.services.upload.SilenceForm
import com.openlattice.chronicle.collection.device.HealthConnectScopeStore
import com.openlattice.chronicle.collection.directboot.clearDirectBootSensorBuffer
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.identification.DeviceUser
import com.openlattice.chronicle.security.InvitedServerCa
import com.openlattice.chronicle.utils.recoverLocalFailure
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

// Enrollment identity keys live in :collection-base and are re-exported here.
const val PARTICIPANT_ID = ENROLLMENT_PARTICIPANT_ID
const val AWARENESS_NOTIFICATIONS_ENABLED = "notificationsEnabled"
const val STUDY_ID = ENROLLMENT_STUDY_ID
const val ORGANIZATION_ID = "organizationId"
const val PARTICIPATION_STATUS = "participationStatus"
/** Local pause history: one "millis OLD NEW" line per participation status change (19 Dec). */
const val PARTICIPATION_HISTORY = "participationHistory"
internal const val PARTICIPATION_HISTORY_LIMIT = 500

/** One participation status change as this phone learned it. */
data class ParticipationChange(val atMillis: Long, val from: ParticipationStatus, val to: ParticipationStatus)

/** Appends [change] to the stored [history] lines, keeping the newest [PARTICIPATION_HISTORY_LIMIT]. */
internal fun appendParticipationChange(history: String?, change: ParticipationChange): String =
    (history.orEmpty().lines().filter { it.isNotBlank() } + "${change.atMillis} ${change.from.name} ${change.to.name}")
        .takeLast(PARTICIPATION_HISTORY_LIMIT).joinToString("\n")

/** The stored lines as changes, oldest first; a line this build cannot read is skipped. */
internal fun parseParticipationHistory(history: String?): List<ParticipationChange> =
    history.orEmpty().lines().mapNotNull { line ->
        val parts = line.split(' ')
        runCatching {
            ParticipationChange(parts[0].toLong(), ParticipationStatus.valueOf(parts[1]), ParticipationStatus.valueOf(parts[2]))
        }.getOrNull()
    }
const val MOBILE_REMINDER_REQUEST_CODES = "mobileReminderRequestCodes"
/** Participant's user-identification switch. Stored key, never a translatable resource. */
const val IDENTIFY_USER = "identify_user"
/** Mirror of the current target user. Stored key, never a translatable resource. */
const val CURRENT_USER = "current_user"
/** Current answer for Settings, independent of any earlier changes still awaiting upload. */
const val SHARED_DEVICE = "shared_device"
const val SHARED_DEVICE_PENDING_AT = "shared_device_pending_at"
private const val PENDING_SHARING_ANSWERS = "pending_sharing_answers"
private const val LAST_SHARING_ANSWER = "last_sharing_answer"
private const val SHARING_CLOCK_EPOCH = "sharing_clock_epoch"

val INVALID_STUDY_ID = UUID(0, 0)

open class EnrollmentPreferences internal constructor(protected val context: Context) {
    protected val settings = try {
        EncryptedPrefsHelper.getEncryptedPrefs(context)
    } catch (error: SecurePreferencesUnavailableException) {
        throw LocalStoreRecoveryRequiredException(
            LocalStoreRecoveryReason.INVALID_KEY_MATERIAL, error,
        )
    }

    fun setAwarenessNotificationsEnabled(notificationsEnabled: Boolean) {
        settings.edit()
            .putBoolean(AWARENESS_NOTIFICATIONS_ENABLED, notificationsEnabled)
            .apply()
    }

    fun getAwarenessNotificationsEnabled(): Boolean {
        return settings.getBoolean(AWARENESS_NOTIFICATIONS_ENABLED, false)
    }

    fun getMobileReminderRequestCodes(): Set<Int> = settings
        .getStringSet(MOBILE_REMINDER_REQUEST_CODES, emptySet())
        .orEmpty()
        .mapNotNull(String::toIntOrNull)
        .toSet()

    fun setMobileReminderRequestCodes(requestCodes: Set<Int>) {
        checkLocalStoreWrite(settings.edit()
            .putStringSet(MOBILE_REMINDER_REQUEST_CODES, requestCodes.map(Int::toString).toSet())
            .commit()) { "Unable to persist survey cancellation handles" }
    }

    /** Whether anyone else uses the phone, as the participant last said; null before the first answer. */
    fun getSharedDevice(): Boolean? = if (settings.contains(SHARED_DEVICE)) settings.getBoolean(SHARED_DEVICE, false) else null

    /** Keep tap order even if a clock correction repeats or reverses the timestamps. */
    internal fun pendingSharingAnswers(): List<DeviceSharingAnswer> = synchronized(settings) {
        settings.getString(PENDING_SHARING_ANSWERS, null)?.let {
            return checkNotNull(JsonSerializer.fromJson<List<DeviceSharingAnswer>>(it))
        }
        // A phone updated while offline may still have one unsent answer in the previous format.
        if (!settings.contains(SHARED_DEVICE_PENDING_AT)) return emptyList()
        listOf(sharingAnswer(checkNotNull(getSharedDevice()), settings.getLong(SHARED_DEVICE_PENDING_AT, 0)))
    }

    private fun sharingAnswer(shared: Boolean, millis: Long) =
        DeviceSharingAnswer(shared, Instant.ofEpochMilli(millis).atOffset(ZoneOffset.UTC))

    private fun SharedPreferences.Editor.savePending(answers: List<DeviceSharingAnswer>): SharedPreferences.Editor {
        remove(SHARED_DEVICE_PENDING_AT)
        return if (answers.isEmpty()) remove(PENDING_SHARING_ANSWERS)
        else putString(PENDING_SHARING_ANSWERS, JsonSerializer.toJson(answers))
    }

    /** Saves an answer; [pendingAt] is its time when it still has to be sent through device-sharing. */
    fun setSharedDevice(shared: Boolean, pendingAt: Long?, clock: CaptureClockEvidence? = null) = synchronized(settings) {
        val edit = settings.edit().putBoolean(SHARED_DEVICE, shared)
        if (pendingAt == null) {
            edit.remove(LAST_SHARING_ANSWER).remove(SHARING_CLOCK_EPOCH).savePending(emptyList())
        } else {
            val pending = pendingSharingAnswers()
            // The server identifies a retry by answer and timestamp. Two taps may share a millisecond.
            val previous = pending.lastOrNull()?.answeredAt?.toInstant()?.toEpochMilli()
                ?: settings.getLong(LAST_SHARING_ANSWER, Long.MIN_VALUE)
            // A newly calibrated clock can prove an earlier wall-time estimate impossible. Keep that retry's
            // wire identity intact, but do not force every subsequent answer into the future.
            val corrected = clock != null && previous > clock.serverTimes.last &&
                clock.clockEpoch != settings.getString(SHARING_CLOCK_EPOCH, null)
            val assigned = if (corrected) pendingAt else maxOf(pendingAt, previous + 1)
            edit.putString(SHARING_CLOCK_EPOCH, clock?.clockEpoch)
            edit.putLong(LAST_SHARING_ANSWER, assigned).savePending(pending + sharingAnswer(shared, assigned))
        }
        checkLocalStoreWrite(edit.commit()) {
            "Failed to persist the shared-phone answer"
        }
    }

    internal fun markSharedDeviceSent(answer: DeviceSharingAnswer) = synchronized(settings) {
        val pending = pendingSharingAnswers()
        if (pending.firstOrNull() != answer) return@synchronized
        val last = pending.last().answeredAt.toInstant().toEpochMilli()
        checkLocalStoreWrite(settings.edit().putLong(LAST_SHARING_ANSWER, last).savePending(pending.drop(1)).commit()) {
            "Failed to persist the shared-phone answer"
        }
    }

    fun toggleBatteryOptimizationDialog(enable: Boolean) {
        settings
            .edit()
            .putBoolean(context.getString(R.string.disable_battery_optimization_dialog), enable)
            .apply()
    }

    fun isBatteryOptimizationDialogEnabled(): Boolean {
        // Default true: nothing in production ever toggled this on, so the Doze-exemption
        // prompt was dead code and enrolled devices were never asked to exempt Chronicle
        // from battery optimization. Tests (and a future settings toggle) can still opt out.
        return settings.getBoolean(
            context.getString(R.string.disable_battery_optimization_dialog),
            true
        )
    }

    fun toggleHibernationExemptionDialog(enable: Boolean) {
        settings
            .edit()
            .putBoolean(context.getString(R.string.disable_hibernation_exemption_dialog), enable)
            .apply()
    }

    fun isHibernationExemptionDialogEnabled(): Boolean {
        return settings.getBoolean(
            context.getString(R.string.disable_hibernation_exemption_dialog),
            true
        )
    }

    fun toggleOemGuidanceDialog(enable: Boolean) {
        settings
            .edit()
            .putBoolean(context.getString(R.string.disable_oem_guidance_dialog), enable)
            .apply()
    }

    fun isOemGuidanceDialogEnabled(): Boolean {
        return settings.getBoolean(
            context.getString(R.string.disable_oem_guidance_dialog),
            true
        )
    }

    fun toggleBackgroundDataDialog(enable: Boolean) {
        settings
            .edit()
            .putBoolean(context.getString(R.string.disable_background_data_dialog), enable)
            .apply()
    }

    fun isBackgroundDataDialogEnabled(): Boolean {
        return settings.getBoolean(
            context.getString(R.string.disable_background_data_dialog),
            true
        )
    }
}

class EnrollmentSettings(context: Context) : EnrollmentPreferences(context) {
    private var participantId: String
    private var studyId: UUID

    private val chronicleDb: ChronicleDb by lazy { ChronicleDb.getInstance(context) }
    private val userStorageQueue: UserStorageQueue by lazy { chronicleDb.userQueueEntryData() }

    init {
        val studyIdString = settings.getString(STUDY_ID, "") ?: ""
        participantId = settings.getString(PARTICIPANT_ID, "") ?: ""
        studyId = try {
            UUID.fromString(studyIdString)
        } catch (_: IllegalArgumentException) {
            INVALID_STUDY_ID
        }
    }

    fun isEnrolled(): Boolean = isEnrolled(strictStorage = false)

    /** Persistence gates retry on storage faults instead of treating them as a consent refusal. */
    fun isEnrolledOrThrow(): Boolean = isEnrolled(strictStorage = true)

    /** Dashboard access survives a participant pausing uploads. */
    @WorkerThread
    fun hasConfiguredEnrollmentOrThrow(): Boolean = configuredEnrollment(strictStorage = true) != null

    internal fun hasEnrollmentIdentity(): Boolean = studyId != INVALID_STUDY_ID && participantId.isNotBlank()

    private fun isEnrolled(strictStorage: Boolean): Boolean {
        if (!hasEnrollmentIdentity()) return false
        if (Looper.myLooper() == Looper.getMainLooper()) {
            ResearchPersistenceGate.executeAsync {
                recoverLocalFailure<Unit>({ isEnrolled(strictStorage = true) }) { error ->
                    ResearchPersistenceGate.closeForPersistenceFailure()
                    Log.e("EnrollmentSettings", "Queued enrollment reconciliation failed; collection closed", error)
                }
            }
            return ResearchPersistenceGate.isEnrolledSnapshot(studyId, participantId)
        }
        return configuredEnrollment(strictStorage)?.enabled == true
    }

    internal fun configuredEnrollment(strictStorage: Boolean): UploadServerEntity? {
        if (!hasEnrollmentIdentity()) return null
        val server = recoverLocalFailure({
            chronicleDb.uploadServerDao().getConfiguredServer()
        }) { error ->
            // A transient storage failure is not evidence that the enrollment disappeared.
            if (strictStorage) throw error
            return null
        }
        if (server == null || server.studyId != studyId.toString() || server.participantId != participantId) {
            reconcileOrphanedEnrollment()
            return null
        }
        return server.takeIf {
            server.enrollmentSetupComplete &&
            server.sourceRandomDeviceId.isNotBlank() &&
            server.hasDeviceCredential()
        }
    }

    private fun reconcileOrphanedEnrollment() {
        recoverLocalFailure({
            val reconcile = {
                ResearchPersistenceGate.enrollmentMutation(context) {
                    val currentSettings = EnrollmentSettings(context)
                    val current = ChronicleDb.getInstance(context).uploadServerDao().getConfiguredServer()
                    val sameEnrollment = currentSettings.getStudyId() == studyId && currentSettings.getParticipantId() == participantId
                    val sameServer = current?.studyId == studyId.toString() && current.participantId == participantId
                    if (sameEnrollment && !sameServer) {
                        currentSettings.clearOrphanedEnrollmentState()
                    }
                }
            }
            if (ResearchPersistenceGate.canStopOnCurrentThread() && !chronicleDb.inTransaction()) {
                reconcile()
            } else {
                ResearchPersistenceGate.executeAsync(reconcile)
            }
        }) { error ->
            Log.e("EnrollmentSettings", "Enrollment reconciliation could not be persisted", error)
            throw LocalStoreRecoveryRequiredException(
                LocalStoreRecoveryReason.KEY_PERSISTENCE_FAILED, error,
            )
        }
    }

    /** Clears non-authoritative identity/configuration when Room has no matching destination. */
    private fun clearOrphanedEnrollmentState() {
        // A transient or replaced destination is not evidence of explicit erasure. Keep the
        // local encryption material and data so an enrollment recovery can still reconcile them.
        clearEnrollment()
    }

    fun getParticipantId(): String {
        return participantId
    }

    fun getStudyId(): UUID {
        return studyId
    }

    fun setParticipantId(newParticipantId: String) = ResearchPersistenceGate.enrollmentUpdate(context) {
        participantId = newParticipantId
        checkLocalStoreWrite(settings.edit().putString(PARTICIPANT_ID, newParticipantId).commit()) { "Failed to persist participant id" }
    }

    fun setStudyId(newStudyId: UUID) = ResearchPersistenceGate.enrollmentUpdate(context) {
        val changed = studyId != newStudyId
        if (changed) InteractionPolicySettings.invalidateMemoryCache()
        val editor = settings.edit().putString(STUDY_ID, newStudyId.toString())
        if (changed) editor.remove(INTERACTION_POLICY_SNAPSHOT_KEY)
        checkLocalStoreWrite(editor.commit()) { "Failed to persist study id" }
        studyId = newStudyId
    }

    fun setParticipationStatus(participationStatus: ParticipationStatus) =
        ResearchPersistenceGate.enrollmentUpdate(context) {
        val previous = getParticipationStatus()
        val changed = previous != participationStatus
        if (changed) InteractionPolicySettings.invalidateMemoryCache()
        val editor = settings.edit()
            .putString(PARTICIPATION_STATUS, participationStatus.toString())
        if (changed) {
            editor.remove(INTERACTION_POLICY_SNAPSHOT_KEY)
            // Every pause and resume, with the time this phone learned it, kept on the phone.
            editor.putString(PARTICIPATION_HISTORY, appendParticipationChange(settings.getString(PARTICIPATION_HISTORY, null),
                ParticipationChange(System.currentTimeMillis(), previous, participationStatus)))
        }
        checkLocalStoreWrite(editor.commit()) { "Failed to persist participation status" }
        // A participant no longer ENROLLED must not be collected for during a future
        // direct-boot window; the snapshot is rewritten from live gate reads when (if)
        // collection resumes. Fail closed.
        if (changed && participationStatus != ParticipationStatus.ENROLLED) {
            clearDirectBootSensorSnapshot(context)
        }
    }

    /** Every participation status change this phone has seen, oldest first (pauses included). */
    fun getParticipationHistory(): List<ParticipationChange> =
        parseParticipationHistory(settings.getString(PARTICIPATION_HISTORY, null))

    fun getParticipationStatus(): ParticipationStatus {
        val status = settings.getString(PARTICIPATION_STATUS, ParticipationStatus.UNKNOWN.name)
            ?: ParticipationStatus.UNKNOWN.name

        return try {
            ParticipationStatus.valueOf(status)
        } catch (_: IllegalArgumentException) {
            ParticipationStatus.UNKNOWN
        }
    }

    /** Clears identity; withdrawal or confirmed server erasure also removes retained local data. */
    fun clearEnrollment(eraseLocalData: Boolean = false, diagnostics: LocalUploadDiagnosticsStore? = null) =
        ResearchPersistenceGate.enrollmentUpdate(context) {
        InvitedServerCa.clear(context)
        InteractionPolicySettings.invalidateMemoryCache()
        eraseSurveyArtifacts(context)
        // Retire collection permission even when identity is temporarily orphaned.
        clearDirectBootSensorSnapshot(context)
        if (eraseLocalData) {
            checkLocalStoreWrite(clearDirectBootSensorBuffer(context)) {
                "Failed to clear direct-boot research samples"
            }
        }
        HealthConnectScopeStore.of(context).clear()
        if (eraseLocalData) (diagnostics ?: LocalUploadDiagnosticsStore.of(context)).clear()
        checkLocalStoreWrite(settings.edit()
            .removeEnrollmentIdentity()
            .commit()) {
            "Failed to clear persisted enrollment state"
        }
        participantId = ""
        studyId = INVALID_STUDY_ID
    }


    /**
     * Appends a [UserQueueEntry] to the `userQueue` Room table and writes the `current_user`
     * EncryptedSharedPreferences key. Room commits before the preference mirror is updated, and
     * the displayed selection is derived from that same committed history.
     *
     * Callers route through `:app`'s `collection.identification.TargetUserRouter`, which delegates
     * here; `preferences` must not depend on `collection.*`.
     */
    fun setTargetUser(user: String) {
        userStorageQueue.insertEntries(listOf(UserQueueEntry(user = user)))
        checkLocalStoreWrite(settings.edit().putString(CURRENT_USER, user).commit()) {
            "Failed to persist current-user preference"
        }
    }

    fun getCurrentUser(): String? {
        return DeviceUser.current(userStorageQueue.currentUserOr(DeviceUser.NOT_SET.stored))
    }

    fun isUserIdentificationEnabled(): Boolean {
        return getSharedDevice() == true && isUserIdentificationStudyAuthorized() && isUserIdentificationSwitchOn()
    }

    /** Usage polls still need labels captured before sharing stopped. The reset marks that boundary. */
    fun isUserIdentificationSwitchOn(): Boolean {
        if (settings.getBoolean(IDENTIFY_USER, false)) return true
        val state = CollectionLoopStore.of(context).loadAll()[AndroidCollectionSource.USER_IDENTIFICATION]
        return state?.requiredApplied == true && state.collectsWhenEnrolled
    }

    /**
     * Turns the "who is using this device" prompt on when the participant accepts the module: accepting it is agreeing to
     * be asked after each unlock. Only optional prompts can be turned off in Settings.
     */
    fun turnOnUserIdentificationSwitch() = checkLocalStoreWrite(settings.edit().putBoolean(IDENTIFY_USER, true).commit()) {
        "Failed to persist identify-user preference"
    }

    /** Current study settings and consent authorize the module; the local toggle narrows it. */
    fun isUserIdentificationStudyAuthorized(): Boolean = recoverLocalFailure({
        configuredStudyModuleEnabled(
            chronicleDb.uploadServerDao().getConfiguredServer(),
            studyId,
            participantId,
            AndroidCollectionSource.USER_IDENTIFICATION,
            CollectionLoopStore.of(context)
                .loadAll()[AndroidCollectionSource.USER_IDENTIFICATION],
        )
    }) { false }

    fun closeDb() {
        // Singleton DB — no close needed
    }

    companion object {
        /**
         * Clears only enrollment identity and the direct-boot snapshot and buffer, without opening
         * Room. This is reserved for the explicit local-store recovery screen, where constructing
         * [EnrollmentSettings] would immediately retry the failed database open.
         */
        fun clearForLocalStoreRecovery(context: Context) {
            SilenceForm.clear(context)
            InvitedServerCa.clear(context)
            InteractionPolicySettings.invalidateMemoryCache()
            clearDirectBootSensorSnapshot(context)
            checkLocalStoreWrite(clearDirectBootSensorBuffer(context)) {
                "Failed to clear direct-boot research samples during local-store recovery"
            }
            val prefs = EncryptedPrefsHelper.getEncryptedPrefs(context.applicationContext)
            checkLocalStoreWrite(
                prefs.edit()
                    .removeEnrollmentIdentity()
                    .commit(),
            ) {
                "Failed to clear enrollment state during local-store recovery"
            }
        }
    }

}

private fun SharedPreferences.Editor.removeEnrollmentIdentity() =
    remove(PARTICIPANT_ID)
        .remove(STUDY_ID)
        .remove(ORGANIZATION_ID)
        .remove(PARTICIPATION_STATUS)
        .remove(PARTICIPATION_HISTORY)
        .remove(AWARENESS_NOTIFICATIONS_ENABLED)
        .remove(MOBILE_REMINDER_REQUEST_CODES)
        .remove(INTERACTION_POLICY_SNAPSHOT_KEY)
        .remove(IDENTIFY_USER)
        .remove(CURRENT_USER)
        .remove(SHARED_DEVICE)
        .remove(SHARED_DEVICE_PENDING_AT)
        .remove(PENDING_SHARING_ANSWERS)
        .remove(LAST_SHARING_ANSWER)
        .remove(SHARING_CLOCK_EPOCH)

fun getDevice(): AndroidDevice {
    return AndroidDevice(
        Build.DEVICE,
        Build.MODEL,
        Build.VERSION.CODENAME,
        Build.BRAND,
        Build.VERSION.RELEASE,
        Build.VERSION.SDK_INT.toString(),
        Build.PRODUCT,
    )
}
