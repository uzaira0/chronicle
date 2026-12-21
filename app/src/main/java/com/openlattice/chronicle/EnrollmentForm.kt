package com.openlattice.chronicle

import com.openlattice.chronicle.ui.Panel
import com.openlattice.chronicle.ui.segments
import com.openlattice.chronicle.ui.successRows
import android.content.Context
import android.os.SystemClock
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

internal sealed interface EnrollmentScreen {
    val message: Int?
    data class Editing(@param:StringRes override val message: Int? = null) : EnrollmentScreen
    data class Reviewing(val loading: Boolean = true, @param:StringRes override val message: Int? = null) : EnrollmentScreen
    /** [startedAt] is [SystemClock.elapsedRealtime] when the participant's choices were sent; a rotation keeps it. */
    data class Submitting @JvmOverloads constructor(
        @param:StringRes override val message: Int? = null,
        val step: EnrollmentStep = EnrollmentStep.SENDING,
        val startedAt: Long = SystemClock.elapsedRealtime(),
    ) : EnrollmentScreen
    data class Recovery(val kind: RecoveryKind, @param:StringRes override val message: Int = kind.message) : EnrollmentScreen
    data class Result(@param:StringRes override val message: Int) : EnrollmentScreen
    data class Failure(@param:StringRes override val message: Int) : EnrollmentScreen
    data class Blocked(val notice: String, @param:StringRes override val message: Int? = null) : EnrollmentScreen
}

/** What the phone is doing between the participant's last choice and "Your device is enrolled." */
internal enum class EnrollmentStep(@param:StringRes val label: Int) {
    /** Until the server answers; it answers once the study's consent copy is saved. */
    SENDING(R.string.enrolling_step_sending),
    /** Local setup and the server's acknowledgment of the participant's choices. */
    SETTING_UP(R.string.enrolling_step_setting_up),
}

internal enum class RecoveryKind(@param:StringRes val message: Int) {
    PENDING(R.string.enrollment_pending_retry),
    ISSUED(R.string.enrollment_issued_retry),
    STATUS_UNAVAILABLE(R.string.enrollment_recovery_unavailable),
    CANCELLING(R.string.enrollment_pending_retry),
    CANCELLATION_FAILED(R.string.enrollment_cancel_failed);

    val canCancel get() = this == PENDING || this == CANCELLING || this == CANCELLATION_FAILED

    /** Every recovery but a running cancellation offers a retry. */
    val canRetry get() = this != CANCELLING
}

internal val EnrollmentScreen.isBusy: Boolean
    get() = when (this) {
        is EnrollmentScreen.Reviewing -> loading
        is EnrollmentScreen.Submitting -> true
        is EnrollmentScreen.Recovery -> kind == RecoveryKind.CANCELLING
        is EnrollmentScreen.Editing, is EnrollmentScreen.Result, is EnrollmentScreen.Failure, is EnrollmentScreen.Blocked -> false
    }

internal fun EnrollmentScreen.withMessage(@StringRes message: Int): EnrollmentScreen = when (this) {
    is EnrollmentScreen.Editing -> copy(message = message)
    is EnrollmentScreen.Reviewing -> copy(message = message)
    is EnrollmentScreen.Submitting -> copy(message = message)
    is EnrollmentScreen.Recovery -> copy(message = message)
    is EnrollmentScreen.Result -> copy(message = message)
    is EnrollmentScreen.Failure -> copy(message = message)
    is EnrollmentScreen.Blocked -> copy(message = message)
}

internal class EnrollmentForm(
    private val activity: AppCompatActivity,
    onSubmit: () -> Unit,
    onDone: () -> Unit,
) {
    private val studyIdText = activity.findViewById<TextInputEditText>(R.id.studyIdText)
    private val participantIdText = activity.findViewById<TextInputEditText>(R.id.participantIdText)
    private val statusMessageText = activity.findViewById<TextView>(R.id.statusMessage)
    private val waitSteps = activity.findViewById<View>(R.id.enrollmentWait)
    private val elapsedText = activity.findViewById<TextView>(R.id.enrollmentElapsed)
    private val submitBtn = activity.findViewById<MaterialButton>(R.id.button)
    private val doneBtn = activity.findViewById<MaterialButton>(R.id.doneButton)
    private val participantIdTextView = activity.findViewById<TextView>(R.id.participantIdTextView)
    private val studyIdTextView = activity.findViewById<TextView>(R.id.studyIdTextView)
    private val studyIdTextLayout = activity.findViewById<TextInputLayout>(R.id.studyIdTextLayout)
    private val participantIdTextLayout = activity.findViewById<TextInputLayout>(R.id.participantIdTextLayout)
    private val serverUrlText = activity.findViewById<TextInputEditText>(R.id.serverUrlText)
    /** When the current busy screen began; null while the participant can act. */
    private var busySince: Long? = null
    private val tick = Runnable { showElapsed() }


    init {
        submitBtn.setOnClickListener { onSubmit() }
        doneBtn.setOnClickListener { onDone() }
        activity.findViewById<Panel>(R.id.enrolledInstructions).successRows()
    }

    fun prefill(link: EnrollmentLink.Prefill) {
        studyIdText.setText(link.studyId?.toString())
        participantIdText.setText(link.participantId)
        serverUrlText.setText(link.serverUrl)
    }

    fun showTerminalDeletedCount(count: Long?) {
        val summary = activity.findViewById<TextView>(R.id.terminalDeletedCount)
        summary.text = count?.let { activity.getString(R.string.terminal_deleted_count, it) }.orEmpty()
        summary.visibility = if (count == null) View.GONE else View.VISIBLE
    }

    fun render(state: EnrollmentScreen) {
        val result = state is EnrollmentScreen.Result
        val recovery = state as? EnrollmentScreen.Recovery
        renderSections(state, result)
        renderButtons(state, result, recovery)
        renderWait(state)
        renderStatusMessage(state)
        if (state.isBusy && recovery == null) closeKeyBoard()
    }

    /** Which parts of the screen the state shows: the form, its fields, and the enrolled confirmation. */
    private fun renderSections(state: EnrollmentScreen, result: Boolean) {
        val submitting = state is EnrollmentScreen.Submitting
        val blocked = state is EnrollmentScreen.Blocked
        val success = result && state.message == R.string.device_enroll_success
        activity.findViewById<View>(R.id.enrollingTitle).visibility = visibleIf(submitting)
        activity.findViewById<View>(R.id.enrollmentFields).visibility = visibleIf(!(result || submitting))
        activity.findViewById<View>(R.id.flowBack).visibility = visibleIf(!success)
        activity.findViewById<View>(R.id.enrolledMark).visibility = visibleIf(success)
        activity.findViewById<View>(R.id.enrolledInstructions).visibility = visibleIf(success)
        statusMessageText.setTextAppearance(if (success) R.style.Chronicle_FlowTitle else R.style.Chronicle_ReadingBody)
        androidx.core.view.ViewCompat.setAccessibilityHeading(statusMessageText, success)
        listOf(studyIdTextLayout, participantIdTextLayout, studyIdTextView, participantIdTextView).forEach {
            it.visibility = visibleIf(!(result || blocked))
        }
        activity.findViewById<View>(R.id.serverUrlTextLayout).visibility = visibleIf(!blocked)
        activity.findViewById<View>(R.id.serverUrlTextView).visibility = visibleIf(!blocked)
    }

    private fun renderStatusMessage(state: EnrollmentScreen) {
        val message = (state as? EnrollmentScreen.Blocked)?.notice ?: state.message?.let(activity::getString)
            ?: when {
                state is EnrollmentScreen.Submitting -> activity.getString(R.string.enrolling_message)
                state.isBusy -> activity.getString(R.string.enrollment_checking)
                else -> null
            }
        val linkRequired = state is EnrollmentScreen.Editing && state.message == R.string.enrollment_link_required
        activity.findViewById<View>(R.id.enrollmentInstruction).visibility = visibleIf(linkRequired)
        statusMessageText.text = message.orEmpty()
        statusMessageText.visibility = visibleIf(message != null && !linkRequired)
    }

    private fun visibleIf(shown: Boolean) = if (shown) View.VISIBLE else View.GONE

    private fun renderButtons(state: EnrollmentScreen, result: Boolean, recovery: EnrollmentScreen.Recovery?) {
        val canCancel = recovery?.kind?.canCancel == true
        val canRetry = recovery?.kind?.canRetry == true
        submitBtn.isEnabled = canRetry || state is EnrollmentScreen.Editing || state is EnrollmentScreen.Failure
        // A button that cannot be pressed is not shown; INVISIBLE keeps the footer from moving.
        submitBtn.visibility = when {
            result || state is EnrollmentScreen.Blocked -> View.GONE
            submitBtn.isEnabled -> View.VISIBLE
            else -> View.INVISIBLE
        }
        submitBtn.setText(if (canRetry) R.string.enrollment_retry else R.string.action_start_collection)
        doneBtn.isEnabled = recovery?.kind != RecoveryKind.CANCELLING
        doneBtn.visibility = if ((result || canCancel) && doneBtn.isEnabled) View.VISIBLE else View.INVISIBLE
        doneBtn.setText(if (canCancel) R.string.cancel_pending_enrollment else R.string.enrollment_done)
    }

    /**
     * Shows progress without animation (Android's Remove animations setting and a zero animator scale freeze a
     * spinner): the step bar for a submission, and on every busy screen a line counting the seconds.
     */
    private fun renderWait(state: EnrollmentScreen) {
        val submitting = state as? EnrollmentScreen.Submitting
        waitSteps.visibility = if (submitting == null) View.GONE else View.VISIBLE
        if (submitting != null) {
            val count = EnrollmentStep.entries.size
            val current = submitting.step.ordinal
            activity.findViewById<LinearLayout>(R.id.enrollmentWaitSegments).segments(current, count)
            activity.findViewById<TextView>(R.id.enrollmentWaitStep).text = activity.getString(R.string.orientation_step_line,
                activity.getString(submitting.step.label), activity.getString(R.string.orientation_step, current + 1, count))
        }
        busySince = when {
            submitting != null -> submitting.startedAt
            state.isBusy -> busySince ?: SystemClock.elapsedRealtime()
            else -> null
        }
        showElapsed()
    }

    private fun showElapsed() {
        elapsedText.removeCallbacks(tick)
        val since = busySince
        if (since == null) {
            elapsedText.visibility = View.GONE
            return
        }
        val elapsed = SystemClock.elapsedRealtime() - since
        val seconds = (elapsed / 1000).toInt()
        elapsedText.text = activity.resources.getQuantityString(R.plurals.enrollment_elapsed, seconds, seconds)
        // Before the first second the line keeps its space, so the screen does not move when it appears.
        elapsedText.visibility = if (seconds > 0) View.VISIBLE else View.INVISIBLE
        elapsedText.postDelayed(tick, 1000 - elapsed % 1000)
    }

    private fun closeKeyBoard() {
        val view = activity.currentFocus
        if (view != null) {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }

    fun enrollmentInvitation(accessCode: String?): EnrollmentInvitation? {
        listOf(studyIdText, participantIdText, serverUrlText).forEach { it.error = null }
        return when (val result = validateEnrollmentInput(studyIdText.text.toString(), participantIdText.text.toString(),
            serverUrlText.text.toString(), accessCode)) {
            is EnrollmentInputResult.Valid -> result.invitation
            is EnrollmentInputResult.Invalid -> {
                val field = when (result.field) {
                    EnrollmentField.STUDY -> studyIdText
                    EnrollmentField.PARTICIPANT -> participantIdText
                    EnrollmentField.SERVER -> serverUrlText
                    null -> null
                }
                field?.error = activity.getString(result.message)
                render(EnrollmentScreen.Editing(result.message))
                null
            }
        }
    }

}
