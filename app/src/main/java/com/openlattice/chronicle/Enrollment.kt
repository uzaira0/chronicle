package com.openlattice.chronicle

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.openlattice.chronicle.security.CallDeadline
import com.openlattice.chronicle.security.InvitedServerCa

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.openlattice.chronicle.api.EnrollmentPreviewResponse
import com.openlattice.chronicle.api.MobileEnrollmentManifest
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.CollectionLoopCoordinator
import com.openlattice.chronicle.collection.state.CollectionOrientationActivity
import com.openlattice.chronicle.collection.state.ConsentPlan
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.CollectionConsentCopy
import com.openlattice.chronicle.constants.TelemetryEvents
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.preferences.SecurePreferencesUnavailableException
import com.openlattice.chronicle.preferences.getDevice
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.services.upload.UploadWorker
import com.openlattice.chronicle.services.withdrawal.WithdrawalStateStore
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LocalStoreRecoveryRequiredException
import com.openlattice.chronicle.storage.SingleEnrollmentConflictException
import com.openlattice.chronicle.storage.SingleEnrollmentResolution
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.resolveSingleEnrollment
import com.openlattice.chronicle.telemetry.LocalTelemetry
import com.openlattice.chronicle.ui.openStoreRecovery
import com.openlattice.chronicle.utils.Utils
import com.openlattice.chronicle.utils.recoverCallFailure
import com.openlattice.chronicle.utils.recoverLocalFailure
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class Enrollment(private val executor: ExecutorService = Executors.newSingleThreadExecutor()) : AppCompatActivity() {
    private val mHandler = object : Handler(Looper.getMainLooper()) {}

    private fun postIfCurrent(action: () -> Unit) {
        mHandler.post { if (!isFinishing && !isDestroyed) action() }
    }

    override fun onDestroy() {
        val durableAttempt = screen is EnrollmentScreen.Submitting || screen is EnrollmentScreen.Recovery
        if (isFinishing && ::wizard.isInitialized && !durableAttempt) {
            executor.execute {
                recoverLocalFailure({
                    val trustGeneration = wizard.invitationTrustGeneration ?: return@execute
                    ResearchPersistenceGate.enrollmentMutation(applicationContext) {
                        if (ChronicleDb.getInstance(applicationContext).uploadServerDao().getConfiguredServer() == null) {
                            InvitedServerCa.clear(applicationContext, trustGeneration)
                        }
                    }
                }) { error ->
                    Log.e(javaClass.simpleName, "Abandoned invitation cleanup failed (${error.javaClass.simpleName})")
                }
            }
        }
        executor.shutdown()
        mHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private lateinit var form: EnrollmentForm
    private var screen: EnrollmentScreen = EnrollmentScreen.Editing()

    /** The participant's start screen check: recovery of an earlier attempt, then the pending invitation. */
    private var startupCheckRunning = false

    private fun render(state: EnrollmentScreen) {
        screen = state
        form.render(when {
            wizard.linkRefused -> state.withMessage(R.string.enrollment_finish_current_first)
            state is EnrollmentScreen.Editing && state.message == null && wizard.accessCode == null ->
                state.withMessage(R.string.enrollment_link_required)
            else -> state
        })
    }

    /**
     * Only an enrollment attempt that has begun refuses a new link: one under review or in the consent wizard, one
     * being submitted, or a recovery cancellation. Every other screen hands the link to the startup check.
     */
    private val attemptInProgress: Boolean
        get() = wizard.step is WizardStep.Reviewed || wizard.pendingReview != null ||
            wizard.submissionState.value is EnrollmentScreen.Submitting ||
            (screen as? EnrollmentScreen.Recovery)?.kind == RecoveryKind.CANCELLING

    /**
     * Context held across the disclosure / orientation wizard launches so the result callback can
     * enroll with the very setting consent was shown for (consent-before-enroll; no second settings
     * fetch). Held in a ViewModel so a configuration change (rotation during the wizard) keeps it;
     * memory only — the one-time credential never goes into a saved-state Bundle, disk or logs.
     */
    internal class WizardState(private val reviewDispatcher: CoroutineDispatcher = Dispatchers.IO) : ViewModel() {
        @Volatile var invitationTrustGeneration: Long? = null
        var step: WizardStep = WizardStep.Idle
        val submissionState = MutableLiveData<EnrollmentScreen?>()
        var pendingReview: EnrollmentInvitation? = null
        val reviewResult = MutableLiveData<EnrollmentReview?>()
        /**
         * The newest link not yet prefilled, held from the moment its credential is stripped from the Intent: the
         * Activity's Intent never carries the credential again, so nothing else may be read for it.
         */
        var pendingInvitation: PendingInvitation? = null
        /** The launch Intent is read once per ViewModel: a recreated screen's Intent is the stripped one. */
        private var launchIntentHeld = false
        /** A link arrived during an attempt in progress and was not used; the participant has not acted since. */
        var linkRefused = false
        /** Decisions waiting for the shared-phone answer; kept so a rotation shows the question again. */
        var pendingSharedDeviceQuestion: Pair<Set<AndroidCollectionSource>, Set<AndroidCollectionSource>>? = null
        val accessCode: String?
            get() = when (val current = step) {
                WizardStep.Idle -> null
                is WizardStep.Invited -> current.accessCode
                is WizardStep.Reviewed -> current.invitation.accessCode
            }

        fun takePendingInvitation(): PendingInvitation? = pendingInvitation.also { pendingInvitation = null }

        fun holdLaunchIntent(launch: Intent) {
            if (launchIntentHeld) return
            launchIntentHeld = true
            holdInvitation(launch)
        }

        /** Strips the credential at once; a link replaces the pending invitation, so the newest link wins. */
        fun holdInvitation(source: Intent) {
            val accessCode = detachEnrollmentCredential(source)
            if (source.isInvitation) {
                pendingInvitation = PendingInvitation(checkNotNull(source.data), accessCode)
                linkRefused = false
            }
        }

        /** Ends the attempt. A pending invitation is not part of it and stays until it is handled. */
        fun clear() {
            invitationTrustGeneration = null
            step = WizardStep.Idle
            pendingReview = null
            reviewResult.postValue(null)
        }

        fun review(context: Context, invitation: EnrollmentInvitation) {
            if (pendingReview != null) return
            pendingReview = invitation
            val appContext = context.applicationContext
            viewModelScope.launch {
                reviewResult.value = withContext(reviewDispatcher) {
                    try { resolveEnrollmentReview(appContext, invitation) }
                    catch (error: LocalStoreRecoveryRequiredException) { EnrollmentReview.StorageFailed(error) }
                }
            }
        }
    }
    private lateinit var wizard: WizardState

    internal class PendingInvitation(val link: Uri, val accessCode: String?)

    private val orientationLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result -> onOrientationResult(result.resultCode, result.data) }

    private val disclosureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result -> onDisclosureResult(result.resultCode) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wizard = ViewModelProvider(this)[WizardState::class.java]
        // Opening the encrypted store derives its key, so it runs on the executor ahead of every
        // other enrollment task; a store that needs recovery routes there before any of them posts.
        executor.execute {
            try {
                ChronicleDb.getInstance(applicationContext)
                val withdrawal = try {
                    WithdrawalStateStore(applicationContext)
                } catch (_: SecurePreferencesUnavailableException) {
                    // The optional summary must not block secure storage recovery.
                    return@execute
                }
                postIfCurrent {
                    withdrawal.states.observe(this@Enrollment) {
                        form.showTerminalDeletedCount(withdrawal.terminalDeletedCount())
                    }
                }
            } catch (error: LocalStoreRecoveryRequiredException) {
                postIfCurrent { showStorageRecovery(error) }
            }
        }
        setContentView(R.layout.activity_enrollment)

        form = EnrollmentForm(this, onSubmit = {
            wizard.linkRefused = false
            if (screen is EnrollmentScreen.Recovery) retryRecovery() else reviewThenEnroll()
        }, onDone = {
            wizard.linkRefused = false
            if ((screen as? EnrollmentScreen.Recovery)?.kind?.canCancel == true) cancelPendingEnrollmentRecovery() else handleOnClickDone()
        })

        wizard.submissionState.observe(this, ::onSubmissionState)
        wizard.reviewResult.observe(this) { review ->
            if (review == null) return@observe
            val invitation = wizard.pendingReview ?: return@observe
            wizard.pendingReview = null
            wizard.reviewResult.value = null
            onInvitationReviewed(invitation, review)
        }

        wizard.holdLaunchIntent(intent)
        // Enrollment must load the study's configuration and show its per-module consent before
        // asking for sensitive OS access. Usage Access is requested later from Data Sharing, and
        // only when an accepted, active module actually needs it.
        if (wizard.submissionState.value != null) {
            render(checkNotNull(wizard.submissionState.value))
        } else if (savedInstanceState != null && wizard.step != WizardStep.Idle && wizard.pendingInvitation == null) {
            // Configuration change: the retained invitation / wizard state stays, and the launchers deliver
            // the pending disclosure or orientation result to this new instance.
            render(if (wizard.pendingReview != null) EnrollmentScreen.Reviewing()
                else if (wizard.step is WizardStep.Reviewed) EnrollmentScreen.Reviewing(loading = false)
                else EnrollmentScreen.Editing())
            showSharedDeviceQuestion()
        } else {
            // The previous screen's check, if any, posted to a destroyed screen; its pending invitation is still held.
            runStartupCheck()
        }
    }

    private fun onSubmissionState(state: EnrollmentScreen?) {
        if (state == null) return
        if (state !is EnrollmentScreen.Submitting) wizard.clear()
        render(state)
        if (state is EnrollmentScreen.Editing) handlePendingInvitation()
    }

    /** Coming back to a recovery screen retries it, as opening the app does. */
    override fun onRestart() {
        super.onRestart()
        if (screen is EnrollmentScreen.Recovery) retryRecovery()
    }

    private fun retryRecovery() {
        if ((screen as? EnrollmentScreen.Recovery)?.kind?.canRetry == true) runStartupCheck()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (attemptInProgress) {
            detachEnrollmentCredential(intent)
            if (intent.isInvitation) {
                wizard.linkRefused = true
                render(screen)
            }
            return
        }
        wizard.holdInvitation(intent)
        // A running check reads the pending invitation when it ends.
        if (!startupCheckRunning) runStartupCheck()
    }

    private fun runStartupCheck() {
        startupCheckRunning = true
        wizard.submissionState.value = null
        render(EnrollmentScreen.Reviewing(message = screen.message))
        executor.execute {
            val recovery = EnrollmentRecoveryManager.resumeIfNeeded(applicationContext)
            val enrollmentAlreadyComplete = recovery == EnrollmentRecoveryResult.NONE &&
                runCatching { EnrollmentSettings(applicationContext).hasConfiguredEnrollmentOrThrow() }.getOrDefault(false)
            val enrolled = enrollmentAlreadyComplete || recovery == EnrollmentRecoveryResult.COMPLETED
            val configured = if (enrolled) configuredEnrollment(applicationContext) else null
            postIfCurrent {
                startupCheckRunning = false
                when (recovery) {
                    EnrollmentRecoveryResult.NONE, EnrollmentRecoveryResult.COMPLETED -> if (enrolled) {
                        val opened = wizard.takePendingInvitation()
                        showEnrollmentResult(if (opened == null) R.string.device_enroll_success
                            else existingInvitationMessage(configured, opened.link))
                    } else {
                        render(EnrollmentScreen.Editing())
                        handlePendingInvitation()
                    }
                    EnrollmentRecoveryResult.RETRY_REQUIRED,
                    EnrollmentRecoveryResult.STATUS_UNAVAILABLE -> showIssuedEnrollmentRecoveryRetry(recovery)
                    EnrollmentRecoveryResult.PENDING_RETRY_REQUIRED ->
                        render(EnrollmentScreen.Recovery(RecoveryKind.PENDING))
                    EnrollmentRecoveryResult.TERMINAL_FAILURE,
                    EnrollmentRecoveryResult.CANCELLED, EnrollmentRecoveryResult.STUDY_CHANGED,
                    EnrollmentRecoveryResult.PARTICIPANT_DEVICE_ALREADY_ENROLLED,
                    EnrollmentRecoveryResult.PARTICIPANT_LIMIT_REACHED,
                    EnrollmentRecoveryResult.SERVER_INCOMPATIBLE,
                    EnrollmentRecoveryResult.SERVER_REFUSED -> {
                        wizard.clear()
                        handlePendingInvitation()
                        render(EnrollmentScreen.Editing(recoveryEndMessage(recovery) ?: R.string.enrollment_recovery_unrecoverable))
                    }
                }
            }
        }
    }

    private fun handlePendingInvitation() {
        val invitation = wizard.pendingInvitation ?: return
        wizard.submissionState.value = null
        when (val link = parseEnrollmentLink(invitation.link.toString(), invitation.accessCode)) {
            is EnrollmentLink.Invalid -> {
                wizard.pendingInvitation = null
                endInvitation(EnrollmentScreen.Editing(link.message))
            }
            is EnrollmentLink.Prefill -> {
                // Before any request: the preview fetch already needs the invited root.
                render(EnrollmentScreen.Reviewing())
                executor.execute {
                    try {
                        val trustGeneration = InvitedServerCa.replace(applicationContext, link.serverUrl, link.serverCa)
                        postIfCurrent {
                            // A newer link arrived meanwhile and started its own check, which prefills that link.
                            if (wizard.pendingInvitation !== invitation) return@postIfCurrent
                            wizard.pendingInvitation = null
                            wizard.invitationTrustGeneration = trustGeneration
                            wizard.step = link.accessCode?.let(WizardStep::Invited) ?: WizardStep.Idle
                            form.prefill(link)
                            render(EnrollmentScreen.Editing(screen.message))
                        }
                    } catch (error: LocalStoreRecoveryRequiredException) {
                        postIfCurrent { showStorageRecovery(error) }
                    }
                }
            }
        }
    }

    private fun handleOnClickDone() {
        val intent = Intent.makeMainActivity(ComponentName(this, MainActivity::class.java)).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        startActivity(intent)
        finish()
    }

    private fun cancelPendingEnrollmentRecovery() {
        wizard.submissionState.value = EnrollmentScreen.Recovery(RecoveryKind.CANCELLING,
            screen.message ?: R.string.enrollment_pending_retry)
        executor.execute {
            val cancelled = EnrollmentRecoveryManager.cancelPendingAttempt(applicationContext)
            wizard.submissionState.postValue(if (cancelled) EnrollmentScreen.Editing(R.string.enrollment_attempt_cancelled)
                else EnrollmentScreen.Recovery(RecoveryKind.CANCELLATION_FAILED))
        }
    }

    private fun showIssuedEnrollmentRecoveryRetry(result: EnrollmentRecoveryResult = EnrollmentRecoveryResult.RETRY_REQUIRED) {
        render(EnrollmentScreen.Recovery(if (result == EnrollmentRecoveryResult.RETRY_REQUIRED)
            RecoveryKind.ISSUED else RecoveryKind.STATUS_UNAVAILABLE))
    }

    private fun showEnrollmentResult(message: Int) {
        wizard.clear()
        render(EnrollmentScreen.Result(message))
    }

    private fun showStorageRecovery(error: LocalStoreRecoveryRequiredException) {
        // Only a damaged store ends the attempt. A full disk keeps the wizard and its answers on a screen that is not
        // busy, so the participant can retry or re-open the invitation after freeing space.
        if (openStoreRecovery(error)) {
            wizard.clear()
            finish()
        } else {
            render(EnrollmentScreen.Editing(R.string.settings_control_storage_paused))
        }
    }

    /** Before reservation, cancelling the consent wizard ends the invitation's trust too. */
    private fun endInvitation(state: EnrollmentScreen) {
        val trustGeneration = wizard.invitationTrustGeneration
        wizard.clear()
        if (state is EnrollmentScreen.Blocked) wizard.submissionState.value = state
        render(state)
        executor.execute {
            try {
                if (trustGeneration != null) InvitedServerCa.clear(applicationContext, trustGeneration)
            } catch (error: LocalStoreRecoveryRequiredException) {
                postIfCurrent { showStorageRecovery(error) }
            }
        }
    }

    /** Resolve the invitation to an authoritative disclosure before any enrollment request. */
    private fun reviewThenEnroll() {
        val invitation = form.enrollmentInvitation(wizard.accessCode) ?: return
        render(EnrollmentScreen.Reviewing())
        wizard.review(applicationContext, invitation)
    }

    private fun onInvitationReviewed(invitation: EnrollmentInvitation, review: EnrollmentReview) {
        when (review) {
            is EnrollmentReview.StorageFailed -> showStorageRecovery(review.error)
            is EnrollmentReview.Existing -> showEnrollmentResult(existingEnrollmentMessage(
                review.owner, invitation.serverUrl, invitation.studyId, invitation.participantId))
            is EnrollmentReview.Failed -> render(EnrollmentScreen.Editing(review.message))
            is EnrollmentReview.Blocked -> endInvitation(EnrollmentScreen.Blocked(review.notice))
            is EnrollmentReview.Ready -> {
                wizard.step = WizardStep.Reviewed(invitation, review.preview)
                render(EnrollmentScreen.Reviewing(loading = false))
                disclosureLauncher.launch(StudyDisclosureActivity.intent(this, review.preview))
            }
        }
    }

    private fun onDisclosureResult(resultCode: Int) {
        wizard.linkRefused = false
        val reviewed = wizard.step as? WizardStep.Reviewed
        if (resultCode != RESULT_OK || reviewed == null) {
            endInvitation(EnrollmentScreen.Editing(R.string.enrollment_cancelled_nothing_collected))
            return
        }
        val manifest = reviewed.preview.manifest
        enrollmentBlock(applicationContext, reviewed.preview)?.let {
            endInvitation(EnrollmentScreen.Blocked(it))
            return
        }
        val plan = resolveConsentPlan(applicationContext, manifest.collectionSettings)
        if (plan == null) {
            endInvitation(EnrollmentScreen.Editing(R.string.enrollment_consent_plan_failed))
            return
        }
        if (plan.isEmpty) {
            completePendingEnrollment(emptySet(), emptySet())
        } else {
            orientationLauncher.launch(CollectionOrientationActivity.intent(
                this, plan, originalChronicle = manifest.collectionSettings.originalChronicle,
            ))
        }
    }

    /**
     * Result of the orientation wizard. RESULT_OK → the participant decided every module (every
     * required one accepted); enroll with those decisions. Anything else (incl. a required
     * decline, which the wizard returns as RESULT_CANCELED) → abort, nothing enrolled.
     */
    private fun onOrientationResult(resultCode: Int, data: Intent?) {
        wizard.linkRefused = false
        if (resultCode != RESULT_OK || wizard.step !is WizardStep.Reviewed) {
            endInvitation(EnrollmentScreen.Editing(R.string.enrollment_cancelled_nothing_collected))
            return
        }
        completePendingEnrollment(CollectionOrientationActivity.acceptedFrom(data), CollectionOrientationActivity.declinedFrom(data))
    }

    /**
     * Asks whether anyone else uses the phone before enrolling; the answer is sent as AndroidDevice.sharedDevice and
     * can be changed later in Settings (contract section 5). Kept in [WizardState] across a rotation.
     */
    private fun completePendingEnrollment(accepted: Set<AndroidCollectionSource>, declined: Set<AndroidCollectionSource>) {
        wizard.pendingSharedDeviceQuestion = accepted to declined
        showSharedDeviceQuestion()
    }

    private fun showSharedDeviceQuestion() {
        val (accepted, declined) = wizard.pendingSharedDeviceQuestion ?: return
        fun answer(shared: Boolean) {
            wizard.pendingSharedDeviceQuestion = null
            completePendingEnrollment(accepted, declined, shared)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.enrollment_shared_device_title)
            .setMessage(R.string.enrollment_shared_device_message)
            .setCancelable(false)
            .setPositiveButton(R.string.enrollment_shared_device_yes) { _, _ -> answer(true) }
            .setNegativeButton(R.string.enrollment_shared_device_no) { _, _ -> answer(false) }
            .show()
    }

    private fun completePendingEnrollment(accepted: Set<AndroidCollectionSource>, declined: Set<AndroidCollectionSource>,
                                          sharedDevice: Boolean) {
        val reviewed = wizard.step as? WizardStep.Reviewed
        reviewed?.preview?.let { enrollmentBlock(applicationContext, it) }?.let {
            endInvitation(EnrollmentScreen.Blocked(it))
            return
        }
        val submission = try {
            reviewed?.submission(applicationContext, accepted, declined, sharedDevice)
        } catch (error: IllegalArgumentException) {
            Log.w(javaClass.simpleName, "Consent decisions do not match the study (${error.javaClass.simpleName})")
            endInvitation(EnrollmentScreen.Editing(R.string.enrollment_modules_mismatch))
            return
        }
        if (submission == null) {
            endInvitation(EnrollmentScreen.Editing(R.string.enrollment_state_expired))
            return
        }
        // The server decides whether the invitation expired: the phone's clock may differ from its own.
        val sending = EnrollmentScreen.Submitting()
        wizard.submissionState.value = sending
        executor.execute { submitEnrollment(submission, sending.startedAt) }
    }

    private fun submitEnrollment(submission: EnrollmentSubmission, startedAt: Long) {
        var serverAccepted = false
        recoverCallFailure({
            try {
                reserveEnrollment(applicationContext, submission)
            } catch (error: SingleEnrollmentConflictException) {
                Log.i(javaClass.simpleName, "Enrollment refused while another enrollment is held", error)
                wizard.submissionState.postValue(EnrollmentScreen.Failure(R.string.enrollment_conflict_pending))
                return
            }
            // Recovery owns the durable invitation before the first network request.
            wizard.clear()
            val recovery = EnrollmentRecoveryManager.resumeIfNeeded(applicationContext) {
                wizard.submissionState.postValue(EnrollmentScreen.Submitting(step = EnrollmentStep.SETTING_UP, startedAt = startedAt))
            }
            if (recovery != EnrollmentRecoveryResult.COMPLETED) {
                wizard.submissionState.postValue(enrollmentRecoveryScreen(recovery))
                return
            }
            serverAccepted = true
            finishEnrollment(android.os.SystemClock.elapsedRealtime() - startedAt)
            wizard.submissionState.postValue(EnrollmentScreen.Result(R.string.device_enroll_success))
        }) { error ->
            Log.e(javaClass.canonicalName, "Enrollment setup failed safely (${error.javaClass.simpleName})")
            wizard.submissionState.postValue(EnrollmentScreen.Failure(
                if (serverAccepted) R.string.enrollment_issued_retry else R.string.device_enroll_failure))
        }
    }

}

/**
 * An attempt the server ended for a reason the participant can act on: a cancel, a study edit during review, or a
 * refusal only the study team can resolve (this app version and the server disagree, or the server refused outright).
 */
@StringRes
internal fun recoveryEndMessage(recovery: EnrollmentRecoveryResult): Int? = when (recovery) {
    EnrollmentRecoveryResult.CANCELLED -> R.string.enrollment_attempt_cancelled
    EnrollmentRecoveryResult.STUDY_CHANGED -> R.string.enrollment_study_changed
    EnrollmentRecoveryResult.PARTICIPANT_DEVICE_ALREADY_ENROLLED -> R.string.enrollment_participant_device_exists
    EnrollmentRecoveryResult.PARTICIPANT_LIMIT_REACHED -> R.string.enrollment_participant_limit_reached
    EnrollmentRecoveryResult.SERVER_INCOMPATIBLE -> R.string.enrollment_server_incompatible
    EnrollmentRecoveryResult.SERVER_REFUSED -> R.string.enrollment_server_rejected
    else -> null
}

/** The screen an attempt's recovery result leads to; an end the participant cannot act on is logged. */
private fun enrollmentRecoveryScreen(recovery: EnrollmentRecoveryResult): EnrollmentScreen = when (recovery) {
    EnrollmentRecoveryResult.COMPLETED -> EnrollmentScreen.Result(R.string.device_enroll_success)
    EnrollmentRecoveryResult.RETRY_REQUIRED -> EnrollmentScreen.Recovery(RecoveryKind.ISSUED)
    EnrollmentRecoveryResult.STATUS_UNAVAILABLE, EnrollmentRecoveryResult.NONE -> EnrollmentScreen.Recovery(RecoveryKind.STATUS_UNAVAILABLE)
    EnrollmentRecoveryResult.PENDING_RETRY_REQUIRED -> EnrollmentScreen.Recovery(RecoveryKind.PENDING)
    EnrollmentRecoveryResult.TERMINAL_FAILURE,
    EnrollmentRecoveryResult.SERVER_INCOMPATIBLE,
    EnrollmentRecoveryResult.PARTICIPANT_DEVICE_ALREADY_ENROLLED,
    EnrollmentRecoveryResult.PARTICIPANT_LIMIT_REACHED,
    EnrollmentRecoveryResult.SERVER_REFUSED -> {
        LocalTelemetry.logEvent(TelemetryEvents.ENROLLMENT_FAILURE, null)
        EnrollmentScreen.Failure(recoveryEndMessage(recovery) ?: R.string.enrollment_attempt_rejected)
    }
    EnrollmentRecoveryResult.CANCELLED,
    EnrollmentRecoveryResult.STUDY_CHANGED -> EnrollmentScreen.Editing(recoveryEndMessage(recovery))
}

/**
 * The reservation owns the enrollment's random device id: drawn here, stored on the row, and
 * read back from it by every replay of this attempt. A cancelled or abandoned attempt, a withdrawal or a local-store
 * recovery leaves no id behind, so the next reservation draws a new one.
 */
internal fun reserveEnrollment(context: Context, submission: EnrollmentSubmission) = with(submission) {
    val randomDeviceId = UUID.randomUUID().toString()
    val manifestJson = ChronicleJson.moshi.adapter(MobileEnrollmentManifest::class.java).toJson(preview.manifest)
    val enrollmentAttemptId = UUID.randomUUID().toString()
    val proposedApiKey = generateProposedEnrollmentApiKey()
    val sourceDeviceJson = encodePendingEnrollmentSourceDevice(getDevice().copy(sharedDevice = sharedDevice))
    // The enrollment carries this answer itself; Settings shows it and sends later changes through device-sharing.
    sharedDevice?.let { EnrollmentSettings(context).setSharedDevice(it, pendingAt = null) }
    ResearchPersistenceGate.enrollmentMutation(context) {
        ChronicleDb.getInstance(context).uploadServerDao().reserveSingleEnrollment(
            UploadServerEntity(
                name = preview.manifest.studyTitle,
                url = serverUrl,
                studyId = studyId.toString(),
                participantId = participantId,
                sourceRandomDeviceId = randomDeviceId,
                studyDisclosureJson = manifestJson,
                disclosureVersion = preview.manifest.participantPolicy.version,
                manifestDigest = preview.manifestDigest,
                pendingAcceptedModuleIds = encodePendingEnrollmentModules(partition.accepted),
                pendingDeclinedModuleIds = encodePendingEnrollmentModules(partition.declined),
                pendingUnavailableModuleIds = encodePendingEnrollmentModules(partition.unavailable),
                pendingEnrollmentAttemptId = enrollmentAttemptId,
                pendingEnrollmentAccessCode = enrollmentAccessCode,
                pendingProposedApiKey = proposedApiKey,
                pendingEnrollmentSourceDeviceJson = sourceDeviceJson,
                enabled = false,
                createdAt = OffsetDateTime.now().toString(),
            ),
        ).also { InvitedServerCa.retainOrigin(context, serverUrl) }
    }
}

private fun finishEnrollment(elapsedMillis: Long) {
    Log.i(Enrollment::class.java.simpleName, "Enrollment succeeded ${elapsedMillis} ms after the participant's last choice")
    LocalTelemetry.logEvent(TelemetryEvents.ENROLLMENT_SUCCESS, null)
}

internal sealed interface EnrollmentReview {
    data class StorageFailed(val error: LocalStoreRecoveryRequiredException) : EnrollmentReview
    data class Existing(val owner: UploadServerEntity) : EnrollmentReview
    data class Failed(val message: Int) : EnrollmentReview
    data class Blocked(val notice: String) : EnrollmentReview
    data class Ready(val preview: EnrollmentPreviewResponse) : EnrollmentReview
}

private fun resolveEnrollmentReview(context: Context, invitation: EnrollmentInvitation): EnrollmentReview {
    val existingEnrollment = enrollmentAttempt {
        ChronicleDb.getInstance(context).uploadServerDao().getAll()
    }.getOrElse { error ->
        Log.e(Enrollment::class.java.simpleName, "Failed to read the local enrollment slot (${error.javaClass.simpleName})")
        return EnrollmentReview.Failed(R.string.device_enroll_failure)
    }
    val resolution = resolveSingleEnrollment(existingEnrollment, invitation.serverUrl,
        invitation.studyId.toString(), invitation.participantId)
    if (resolution is SingleEnrollmentResolution.Reject) return EnrollmentReview.Existing(resolution.existing)
    InvitedServerCa.retainOrigin(context, invitation.serverUrl)
    return fetchEnrollmentPreview(context, invitation)
}

private fun EnrollmentPreviewResponse.matchesInvitation(invitation: EnrollmentInvitation): Boolean =
    manifest.studyId == invitation.studyId && manifest.participantId == invitation.participantId &&
        Utils.normalizeTrustedServerUrl(manifest.serverOrigin) == invitation.serverUrl

private fun fetchEnrollmentPreview(context: Context, invitation: EnrollmentInvitation): EnrollmentReview = with(invitation) {
    val outcome = requestEnrollmentPreview(invitation)
    val preview = (outcome as? EnrollmentPreviewOutcome.Verified)?.preview
    val fetched = preview?.takeIf { it.matchesInvitation(invitation) }?.manifest?.collectionSettings
    if (preview != null && fetched != null) {
        enrollmentBlock(context, preview)?.let { return@with EnrollmentReview.Blocked(it) }
        if (resolveConsentPlan(context, fetched) != null) return@with EnrollmentReview.Ready(preview)
    }
    EnrollmentReview.Failed(when {
        outcome is EnrollmentPreviewOutcome.Failed -> outcome.message
        outcome is EnrollmentPreviewOutcome.Verified && fetched == null -> R.string.enrollment_response_unexpected
        fetched != null -> R.string.enrollment_consent_plan_failed
        else -> R.string.enrollment_invitation_unverified
    })
}

private fun requestEnrollmentPreview(invitation: EnrollmentInvitation): EnrollmentPreviewOutcome = with(invitation) {
    // A preview validates the invitation without consuming it and owns the disclosure/settings.
    enrollmentAttempt<EnrollmentPreviewOutcome> {
        EnrollmentPreviewOutcome.Verified(CallDeadline.within(CallDeadline.INTERACTIVE_TIMEOUT_MS) {
            UploadWorker.getChronicleStudyApi(serverUrl)
                .getEnrollmentPreview(studyId, participantId, accessCode)
        })
    }.getOrElse { failure ->
        val error = failure as Exception
        Log.w(Enrollment::class.java.simpleName, "Failed to resolve the enrollment invitation (${error.javaClass.simpleName})")
        EnrollmentPreviewOutcome.Failed(enrollmentRequestFailureMessage(error))
    }.let { outcome -> olderServerEnrollmentMessage(serverUrl)?.let(EnrollmentPreviewOutcome::Failed) ?: outcome }
}

private fun enrollmentBlock(context: Context, preview: EnrollmentPreviewResponse): String? {
    val manifest = preview.manifest
    val unavailable = CollectionLoopCoordinator(context).availability.requiredUnavailableSources(manifest.collectionSettings)
    if (unavailable.isEmpty()) return null
    return buildString {
        appendLine(context.getString(R.string.required_sources_unavailable))
        unavailable.forEach { appendLine(CollectionConsentCopy.unavailableLabel(context, it)) }
        appendLine()
        append(context.getString(R.string.required_sources_enrollment_blocked))
        manifest.participantPolicy.researchContact.takeIf(String::isNotBlank)?.let {
            appendLine()
            append(context.getString(R.string.disclosure_research_contact) + ": " + it)
        }
    }
}

private fun resolveConsentPlan(context: Context, fetched: AndroidCollectionSettings): ConsentPlan? = enrollmentAttempt {
    CollectionLoopCoordinator(context).consentPlanFor(fetched)
}.getOrElse { error ->
    Log.w(Enrollment::class.java.simpleName, "Failed to resolve consent plan (${error.javaClass.simpleName})")
    null
}

private fun existingEnrollmentMessage(existing: UploadServerEntity, serverUrl: String?, studyId: UUID?, participantId: String?): Int {
    val sameInvitation = existing.url == serverUrl && existing.studyId == studyId?.toString() && existing.participantId == participantId
    return if (existing.enrollmentSetupComplete && sameInvitation) {
        R.string.enrollment_already_enrolled
    } else {
        R.string.enrollment_existing_study_rejection
    }
}

/** Removes a one-time invitation capability before the Activity can retain the Intent. */
private fun detachEnrollmentCredential(intent: Intent): String? {
    val data = intent.data ?: return null
    val accessCode = EnrollmentLinkCredential.fromFragment(data.fragment)
    if (data.fragment != null) {
        intent.data = data.buildUpon().fragment(null).build()
    }
    return accessCode
}

private val Intent.isInvitation: Boolean get() = action == Intent.ACTION_VIEW && data != null

/** Reads the database; null when it cannot be read. */
private fun configuredEnrollment(context: Context): UploadServerEntity? = runCatching {
    ChronicleDb.getInstance(context).uploadServerDao().getConfiguredServer()
}.getOrNull()

/** Explains why a reopened invitation cannot enroll this already-enrolled device. */
private fun existingInvitationMessage(existing: UploadServerEntity?, link: Uri): Int {
    if (existing == null) return R.string.server_load_failed
    val invitation = parseEnrollmentLink(link.toString(), null) as? EnrollmentLink.Prefill
    return existingEnrollmentMessage(
        existing, invitation?.serverUrl, invitation?.studyId, invitation?.participantId,
    )
}
