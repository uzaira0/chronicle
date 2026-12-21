package com.openlattice.chronicle

import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.descendants
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class EnrollmentFormTest {
    private data class Rendering(
        val state: EnrollmentScreen,
        val submitVisibility: Int,
        val submitEnabled: Boolean,
        val elapsedVisibility: Int,
        val doneVisibility: Int = View.INVISIBLE,
        val doneEnabled: Boolean = true,
        val message: Int? = null,
    )

    @Test fun everyScreenRendersItsControlsAndMessage() = withForm { activity, form ->
        val cases = listOf(
            // A button that cannot be pressed is hidden; a busy screen says what it is doing.
            Rendering(EnrollmentScreen.Editing(), View.VISIBLE, true, View.GONE),
            Rendering(EnrollmentScreen.Reviewing(), View.INVISIBLE, false, View.INVISIBLE, message = R.string.enrollment_checking),
            Rendering(EnrollmentScreen.Reviewing(loading = false), View.INVISIBLE, false, View.GONE),
            Rendering(EnrollmentScreen.Submitting(), View.INVISIBLE, false, View.INVISIBLE, message = R.string.enrolling_message),
            Rendering(EnrollmentScreen.Recovery(RecoveryKind.PENDING), View.VISIBLE, true, View.GONE,
                doneVisibility = View.VISIBLE, message = R.string.enrollment_pending_retry),
            Rendering(EnrollmentScreen.Recovery(RecoveryKind.ISSUED), View.VISIBLE, true, View.GONE,
                message = R.string.enrollment_issued_retry),
            Rendering(EnrollmentScreen.Recovery(RecoveryKind.STATUS_UNAVAILABLE), View.VISIBLE, true, View.GONE,
                message = R.string.enrollment_recovery_unavailable),
            Rendering(EnrollmentScreen.Recovery(RecoveryKind.CANCELLING), View.INVISIBLE, false, View.INVISIBLE,
                doneVisibility = View.INVISIBLE, doneEnabled = false, message = R.string.enrollment_pending_retry),
            Rendering(EnrollmentScreen.Recovery(RecoveryKind.CANCELLATION_FAILED), View.VISIBLE, true, View.GONE,
                doneVisibility = View.VISIBLE, message = R.string.enrollment_cancel_failed),
            Rendering(EnrollmentScreen.Editing(R.string.enrollment_attempt_cancelled), View.VISIBLE, true, View.GONE,
                message = R.string.enrollment_attempt_cancelled),
            Rendering(EnrollmentScreen.Result(R.string.device_enroll_success), View.GONE, false, View.GONE,
                doneVisibility = View.VISIBLE, message = R.string.device_enroll_success),
            Rendering(EnrollmentScreen.Failure(R.string.device_enroll_failure), View.VISIBLE, true, View.GONE,
                message = R.string.device_enroll_failure),
        )
        cases.forEach { expected ->
            form.render(expected.state)
            val waiting = expected.state is EnrollmentScreen.Submitting
            val heading = activity.findViewById<TextView>(R.id.enrollingTitle)
            assertEquals(if (waiting) View.VISIBLE else View.GONE, heading.visibility)
            if (waiting) assertEquals(activity.getString(R.string.enrolling_title), heading.text.toString())
            assertEquals(if (waiting || expected.state is EnrollmentScreen.Result) View.GONE else View.VISIBLE,
                activity.findViewById<View>(R.id.enrollmentFields).visibility)
            assertEquals(expected.submitVisibility, activity.findViewById<View>(R.id.button).visibility)
            assertEquals(expected.submitEnabled, activity.findViewById<View>(R.id.button).isEnabled)
            // Every recovery screen but a running cancellation offers a retry.
            val retries = (expected.state as? EnrollmentScreen.Recovery)?.kind?.let { it != RecoveryKind.CANCELLING } == true
            assertEquals(activity.getString(if (retries) R.string.enrollment_retry else R.string.action_start_collection),
                activity.findViewById<TextView>(R.id.button).text.toString())
            assertEquals(expected.elapsedVisibility, activity.findViewById<View>(R.id.enrollmentElapsed).visibility)
            assertEquals(if (waiting) View.VISIBLE else View.GONE, activity.findViewById<View>(R.id.enrollmentWait).visibility)
            assertEquals(expected.doneVisibility, activity.findViewById<View>(R.id.doneButton).visibility)
            assertEquals(expected.doneEnabled, activity.findViewById<View>(R.id.doneButton).isEnabled)
            val status = activity.findViewById<TextView>(R.id.statusMessage)
            val statusHidden = expected.message == null || expected.message == R.string.enrollment_link_required
            assertEquals(if (statusHidden) View.GONE else View.VISIBLE, status.visibility)
            expected.message?.let { assertEquals(activity.getString(it), status.text.toString()) }
            val fieldsVisibility = if (expected.state is EnrollmentScreen.Result) View.GONE else View.VISIBLE
            listOf(R.id.studyIdTextLayout, R.id.participantIdTextLayout, R.id.studyIdTextView,
                R.id.participantIdTextView).forEach { id ->
                assertEquals(fieldsVisibility, activity.findViewById<View>(id).visibility)
            }
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.serverUrlTextLayout).visibility)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.serverUrlTextView).visibility)
        }
    }

    // 18 Dec: with animations off the spinner froze into a circular arrow under the form for 25 s, with no text.
    @Test fun waitingShowsStepsAndSecondsWithAnimationsOff() = withForm { activity, form ->
        for (scale in listOf(Settings.Global.ANIMATOR_DURATION_SCALE, Settings.Global.TRANSITION_ANIMATION_SCALE,
                Settings.Global.WINDOW_ANIMATION_SCALE)) Settings.Global.putFloat(activity.contentResolver, scale, 0f)
        val started = SystemClock.elapsedRealtime()
        form.render(EnrollmentScreen.Submitting(startedAt = started))
        val root = activity.window.decorView as ViewGroup
        assertTrue("nothing on the screen may depend on animation", root.descendants.none { it is ProgressBar })
        val step = activity.findViewById<TextView>(R.id.enrollmentWaitStep)
        val segments = activity.findViewById<LinearLayout>(R.id.enrollmentWaitSegments)
        val elapsed = activity.findViewById<TextView>(R.id.enrollmentElapsed)
        fun filled() = (0 until segments.childCount).map {
            (segments.getChildAt(it).background as GradientDrawable).color?.defaultColor == activity.getColor(R.color.eq_primary)
        }
        assertEquals("Sending Your Choices · 1 of 2", step.text.toString())
        assertEquals(listOf(true, false), filled())
        assertEquals(View.INVISIBLE, elapsed.visibility)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals("1 second has passed.", elapsed.text.toString())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11))
        assertEquals(View.VISIBLE, elapsed.visibility)
        assertEquals("12 seconds have passed.", elapsed.text.toString())
        form.render(EnrollmentScreen.Submitting(step = EnrollmentStep.SETTING_UP, startedAt = started))
        assertEquals("Setting Up This Device · 2 of 2", step.text.toString())
        assertEquals(listOf(true, true), filled())
        assertEquals("12 seconds have passed.", elapsed.text.toString())
        form.render(EnrollmentScreen.Result(R.string.device_enroll_success))
        assertEquals(View.GONE, elapsed.visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.enrollmentWait).visibility)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertEquals(View.GONE, elapsed.visibility)
    }

    @Config(qualifiers = "es")
    @Test fun waitingReadsInSpanish() = withForm { activity, form ->
        val started = SystemClock.elapsedRealtime()
        form.render(EnrollmentScreen.Submitting(startedAt = started))
        assertEquals("Registrando este dispositivo", activity.findViewById<TextView>(R.id.enrollingTitle).text.toString())
        assertEquals("Enviando sus decisiones · 1 de 2", activity.findViewById<TextView>(R.id.enrollmentWaitStep).text.toString())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(12))
        assertEquals("Han pasado 12 segundos.", activity.findViewById<TextView>(R.id.enrollmentElapsed).text.toString())
        form.render(EnrollmentScreen.Reviewing())
        assertEquals("Revisando los datos de su registro.", activity.findViewById<TextView>(R.id.statusMessage).text.toString())
    }

    @Test fun terminalCountSurvivesStatusChangesAndClearsForNewEnrollment() = withForm { activity, form ->
        val summary = activity.findViewById<TextView>(R.id.terminalDeletedCount)
        assertEquals(View.GONE, summary.visibility)
        assertFalse(summary.isSaveEnabled)
        form.showTerminalDeletedCount(0L)
        form.render(EnrollmentScreen.Editing(R.string.enrollment_attempt_cancelled))
        assertEquals(View.VISIBLE, summary.visibility)
        assertEquals(activity.getString(R.string.terminal_deleted_count, 0L), summary.text.toString())
        form.showTerminalDeletedCount(null)
        assertEquals(View.GONE, summary.visibility)
        assertTrue(summary.text.isEmpty())
    }

    @Test fun prefillSurvivesRendering() = withForm { activity, form ->
        val link = parseEnrollmentLink("chronicle://enroll?studyId=11111111-1111-1111-1111-111111111111" +
            "&participantId=participant&serverUrl=https%3A%2F%2Flocalhost", "a".repeat(40)) as EnrollmentLink.Prefill
        form.prefill(link)
        form.render(EnrollmentScreen.Submitting())
        form.render(EnrollmentScreen.Failure(R.string.device_enroll_failure))
        assertEquals("participant", activity.findViewById<EditText>(R.id.participantIdText).text.toString())
        val invitation = form.enrollmentInvitation(link.accessCode)
        assertEquals("https://localhost", invitation?.serverUrl)
        assertTrue(invitation?.accessCode == link.accessCode)
        activity.findViewById<EditText>(R.id.participantIdText).setText("")
        assertEquals(null, form.enrollmentInvitation(link.accessCode))
        assertFalse(activity.findViewById<EditText>(R.id.participantIdText).error.isNullOrBlank())
    }

    private fun withForm(action: (AppCompatActivity, EnrollmentForm) -> Unit) {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        controller.setup()
        activity.setContentView(R.layout.activity_enrollment)
        val form = EnrollmentForm(activity, onSubmit = {}, onDone = {})
        try { action(activity, form) } finally { controller.pause().stop().destroy() }
    }

    @Test fun correctedInputClearsItsPreviousError() = withForm { activity, form ->
        activity.findViewById<EditText>(R.id.studyIdText).setText("invalid")
        activity.findViewById<EditText>(R.id.participantIdText).setText("participant")
        activity.findViewById<EditText>(R.id.serverUrlText).setText("https://localhost")
        assertEquals(null, form.enrollmentInvitation("a".repeat(40)))
        activity.findViewById<EditText>(R.id.studyIdText).setText("11111111-1111-1111-1111-111111111111")
        assertTrue(form.enrollmentInvitation("a".repeat(40)) != null)
    }

    @Test fun missingServerIsRejectedByParserAndRenderedByManualEntry() = withForm { activity, form ->
        val parsed = parseEnrollmentLink("chronicle://enroll?studyId=11111111-1111-1111-1111-111111111111", null)
        assertEquals(EnrollmentLink.Invalid(R.string.enrollment_missing_server_url, EnrollmentField.SERVER), parsed)
        assertTrue(activity.findViewById<EditText>(R.id.serverUrlText).text.isNullOrBlank())
        activity.findViewById<EditText>(R.id.studyIdText).setText("11111111-1111-1111-1111-111111111111")
        activity.findViewById<EditText>(R.id.participantIdText).setText("participant")
        assertEquals(null, form.enrollmentInvitation("a".repeat(40)))
        assertEquals(activity.getString(R.string.enrollment_missing_server_url),
            activity.findViewById<TextView>(R.id.statusMessage).text.toString())
    }
}
