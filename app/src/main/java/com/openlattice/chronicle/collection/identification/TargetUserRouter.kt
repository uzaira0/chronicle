package com.openlattice.chronicle.collection.identification

import com.openlattice.chronicle.services.notifications.SharedDevicePromptOutcomes

import android.content.Context
import androidx.annotation.StringRes
import com.openlattice.chronicle.R
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.CollectionGate
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.storage.LocalStoreRecoveryRequiredException
import com.openlattice.chronicle.utils.recoverLocalFailure

internal enum class TargetUserWriteRoute {
    MODULE,
    RESET_TO_UNASSIGNED,
    REJECT,
}

internal fun targetUserWriteRoute(
    studyAuthorized: Boolean,
    participantEnabled: Boolean,
    resettingToUnassigned: Boolean,
): TargetUserWriteRoute = when {
    !studyAuthorized -> TargetUserWriteRoute.REJECT
    participantEnabled -> TargetUserWriteRoute.MODULE
    resettingToUnassigned -> TargetUserWriteRoute.RESET_TO_UNASSIGNED
    else -> TargetUserWriteRoute.REJECT
}

/** Routes authorized user writes through the module; disabling can reset the label. */
object TargetUserRouter {

    fun failureMessage(result: ModuleResult): Int =
        if (result is ModuleResult.Skipped) R.string.user_identification_unavailable else R.string.user_save_failed

    /** What a screen shows for [user]; only [DeviceUser.stored] is ever written. */
    @StringRes
    fun label(user: DeviceUser): Int = when (user) {
        DeviceUser.STUDY_PARTICIPANT -> R.string.user_study_participant_label
        DeviceUser.SOMEONE_ELSE -> R.string.user_someone_else_label
        DeviceUser.NOT_SET -> R.string.user_unassigned_label
    }

    private fun route(context: Context, settings: EnrollmentSettings, reset: Boolean) =
        targetUserWriteRoute(
            studyAuthorized = settings.isUserIdentificationStudyAuthorized(),
            participantEnabled = settings.isUserIdentificationEnabled() &&
                CollectionGate.collects(context, AndroidCollectionSource.USER_IDENTIFICATION),
            resettingToUnassigned = reset,
        )

    fun setTargetUser(
        context: Context,
        user: DeviceUser,
        enrollmentSettings: EnrollmentSettings? = null,
    ): ModuleResult = recoverLocalFailure({
        // Construct inside the guarded block. Default-argument expressions are evaluated by the
        // caller before this method starts, so local-store recovery failures would escape the
        // router's error contract.
        val settings = enrollmentSettings ?: EnrollmentSettings(context)
        val owner = ResearchPersistenceGate.captureOwner(context)
        val spans = SharedDeviceUseSpans.of(context)
        val reset = user == DeviceUser.NOT_SET
        // UsageStats stays outside the prompt lock and Room. A disable may already hold the writer,
        // so only actual answers take the prompt lock, always before acquiring the Room writer.
        val off = if (reset || owner == null) null else spans.previousOff()
        fun save(promptedAt: Long?): ModuleResult {
            var previous: OpenSharedDeviceSpan? = null
            var result: ModuleResult = ModuleResult.Skipped("no active study enrollment")
            var attempted = false
            val persisted = ResearchPersistenceGate.persistIfActive(context, expectedOwner = owner) {
                attempted = true
                synchronized(this) {
                    // Re-read both scope layers inside the same withdrawal barrier as the actual write.
                    // An Activity or notification that was already open cannot outlive study authorization,
                    // a participant toggle-off, or a terminal withdrawal and then persist a late label.
                    // Snapshot with the reset, not while waiting for the writer. A concurrent answer
                    // is either already visible here or newer than the expected id used by closeMissed.
                    if (reset) previous = spans.open()
                    result = when (route(context, settings, reset)) {
                        TargetUserWriteRoute.MODULE -> UserIdentificationModuleHolder.get(context).setTargetUser(user.stored) {
                            if (!reset) spans.answered(user, promptedAt, off = off)
                        }
                        TargetUserWriteRoute.RESET_TO_UNASSIGNED -> {
                            settings.setTargetUser(user.stored)
                            ModuleResult.Ok(1)
                        }
                        TargetUserWriteRoute.REJECT ->
                            ModuleResult.Skipped("user identification is outside the active study scope")
                    }
                }
            }
            check(!attempted || persisted) { "Could not commit the device-user answer" }
            if (persisted && result is ModuleResult.Ok) previous?.let { spans.closeMissed(expected = it) }
            return result
        }
        if (reset) save(null) else SharedDevicePromptOutcomes.of(context).answer(::save)
    }) { error ->
        if (error is LocalStoreRecoveryRequiredException) throw error
        ModuleResult.Failed(
            error,
            redactedMessage = "target-user write failed: ${error.javaClass.simpleName}",
        )
    }
}
