package com.openlattice.chronicle

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.core.view.children
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.api.EnrollmentPreviewResponse
import com.openlattice.chronicle.audit.studyApi
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.collection.state.validateEnrollmentModulePartition
import com.openlattice.chronicle.serialization.ChronicleCallException
import com.openlattice.chronicle.storage.ChronicleDb
import java.io.IOException
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.util.concurrent.PausedExecutorService
import com.openlattice.chronicle.collection.settings.effectiveEnabledSources

/**
 * The invitation waiting to be handled: a link that arrives while the screen runs its own startup check (a fresh
 * launch, or Android recreating a destroyed screen and then delivering the link) is prefilled when the check ends.
 * Only an enrollment attempt in progress refuses a link, and the refusal stays on screen.
 */
@RunWith(RobolectricTestRunner::class)
class EnrollmentPendingInvitationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val first = "participant-001"
    private val second = "participant-002"
    private val firstCode = "a".repeat(40)
    private val secondCode = "b".repeat(40)
    private lateinit var db: ChronicleDb
    private val controllers = mutableListOf<ActivityController<Enrollment>>()
    private val executors = mutableListOf<PausedExecutorService>()

    @Before fun install() { db = EnrollmentTestStores.install(context) }

    @After fun close() {
        controllers.forEach { runCatching { it.pause().stop().destroy() } }
        executors.forEach { it.runAll(); it.shutdown() }
        db.close()
    }

    @Test fun aLinkDeliveredToARecreatedScreenBeforeItsStartupCheckEndsIsPrefilled() {
        val original = launch(Intent(Intent.ACTION_MAIN))
        settle()
        val saved = Bundle()
        original.pause().saveInstanceState(saved).stop()
        // The process was reclaimed: a new screen and a new ViewModel, restored from saved state only.
        val recreated = controller(Intent(Intent.ACTION_MAIN))
        recreated.create(saved).start().postCreate(saved).resume().visible()
        recreated.newIntent(link(first, firstCode))
        settle()
        assertPrefilled(recreated.get(), first, firstCode)
    }

    @Test fun aLinkDuringTheStartupCheckOfAFreshScreenIsPrefilled() {
        val screen = launch(Intent(Intent.ACTION_MAIN))
        screen.newIntent(link(first, firstCode))
        settle()
        assertPrefilled(screen.get(), first, firstCode)
    }

    @Test fun theNewestOfTwoLinksDuringTheStartupCheckWins() {
        val screen = launch(link(first, firstCode))
        screen.newIntent(link(second, secondCode))
        settle()
        assertPrefilled(screen.get(), second, secondCode)
    }

    @Test fun aLinkDuringThePreviewIsRefusedAndTheRefusalOutlastsThePreviewResult() {
        EnrollmentTestStores.api = studyApi { _, _ -> EnrollmentTestStores.enrollmentPreview() }
        val screen = launch(link(first, firstCode))
        settle()
        val activity = screen.get()
        activity.findViewById<View>(R.id.button).performClick()
        screen.newIntent(link(second, secondCode))
        assertEquals(refusal(), status(activity))
        settle()
        assertTrue(shadowOf(activity).peekNextStartedActivityForResult() != null)
        val reviewed = wizard(activity).step as WizardStep.Reviewed
        assertEquals(firstCode, reviewed.invitation.accessCode)
        assertEquals(first, reviewed.invitation.participantId)
        assertEquals(refusal(), status(activity))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.statusMessage).visibility)
        assertEquals(first, field(activity, R.id.participantIdText))

        screen.newIntent(link(second, secondCode))
        settle()
        assertTrue(wizard(activity).step === reviewed)
        assertEquals(refusal(), status(activity))
    }

    @Test fun aLinkWhileSubmittingIsRefusedAndTheAttemptContinues() {
        EnrollmentTestStores.api = studyApi { method, _ ->
            if (method == "getEnrollmentPreview") EnrollmentTestStores.enrollmentPreview() else throw IOException("offline")
        }
        val screen = launch(link(first, firstCode))
        settle()
        val activity = screen.get()
        activity.findViewById<View>(R.id.button).performClick()
        settle()
        val disclosure = shadowOf(activity).nextStartedActivityForResult.intent
        shadowOf(activity).receiveResult(disclosure, Activity.RESULT_OK, null)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(EnrollmentTestStores.answerSharedDeviceQuestion())
        assertTrue(wizard(activity).submissionState.value is EnrollmentScreen.Submitting)
        screen.newIntent(link(second, secondCode))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(refusal(), status(activity))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.statusMessage).visibility)
        assertTrue(wizard(activity).submissionState.value is EnrollmentScreen.Submitting)
        assertEquals(first, field(activity, R.id.participantIdText))
        settle()
        assertEquals(first, db.uploadServerDao().getAll().single().participantId)
    }

    @Test fun aRefusedLinkStaysExplainedWhenThePreviewFails() {
        EnrollmentTestStores.api = studyApi { _, _ -> throw IOException("offline") }
        val screen = launch(link(first, firstCode))
        settle()
        screen.get().findViewById<View>(R.id.button).performClick()
        screen.newIntent(link(second, secondCode))
        settle()
        assertEquals(refusal(), status(screen.get()))
        assertEquals(first, field(screen.get(), R.id.participantIdText))
        assertEquals(firstCode, wizard(screen.get()).accessCode)
        screen.newIntent(link(second, secondCode))
        settle()
        assertPrefilled(screen.get(), second, secondCode)
    }

    @Test fun aRequiredSourceThisBuildCannotCollectBlocksEnrollmentAndNamesTheStudyContact() {
        assumeTrue(BuildConfig.DISTRIBUTION_CHANNEL == "OPEN")
        val source = AndroidCollectionSource.ACCESSIBILITY_INTERACTION
        val base = EnrollmentTestStores.enrollmentPreview(setOf(source, AndroidCollectionSource.UPLOAD_DIAGNOSTICS))
        val settings = base.manifest.collectionSettings
        val preview = base.copy(manifest = base.manifest.copy(collectionSettings = settings.copy(
            sources = settings.sources + (source to settings.sources.getValue(source).copy(required = true)),
        )))
        EnrollmentTestStores.api = studyApi { method, _ ->
            assertEquals("getEnrollmentPreview", method)
            preview
        }
        val activity = launch(link(first, firstCode)).get()
        settle()
        activity.findViewById<View>(R.id.button).performClick()
        settle()
        val notice = status(activity)
        assertTrue(notice.contains("Interaction Events"))
        assertTrue(notice.contains("not available on this device"))
        assertTrue(notice.contains("cannot enroll with this device at this time"))
        assertTrue(notice.contains(preview.manifest.participantPolicy.researchContact))
        assertEquals(null, shadowOf(activity).peekNextStartedActivityForResult())
        assertTrue(db.uploadServerDao().getAll().isEmpty())
    }

    @Test fun aRecoveryRetryAfterANewerLinkHandlesTheNewerLink() {
        reservePendingAttempt("c".repeat(40))
        var status = 503
        // The refusal ends an attempt that already reached the server, so it is withdrawn; 410 says nothing is left to withdraw.
        EnrollmentTestStores.api = studyApi { method, _ ->
            throw ChronicleCallException("POST", "request", "", if (method == "withdrawCurrentEnrollment") 410 else status)
        }
        val screen = launch(link(first, firstCode))
        settle()
        val activity = screen.get()
        assertEquals(activity.getString(R.string.enrollment_retry), activity.findViewById<TextView>(R.id.button).text.toString())
        screen.newIntent(link(second, secondCode))
        settle()
        assertEquals(activity.getString(R.string.enrollment_retry), activity.findViewById<TextView>(R.id.button).text.toString())
        status = 400
        activity.findViewById<View>(R.id.button).performClick()
        settle()
        assertPrefilled(activity, second, secondCode, message = R.string.enrollment_server_incompatible)
    }

    @Test fun replacingAnInvitationWithACodelessLinkRestoresTheInstruction() {
        val screen = launch(link(first, firstCode))
        settle()
        assertPrefilled(screen.get(), first, firstCode)
        screen.newIntent(link(second, ""))
        settle()
        assertEquals(second, field(screen.get(), R.id.participantIdText))
        assertEquals(View.VISIBLE, screen.get().findViewById<View>(R.id.enrollmentInstruction).visibility)
        assertEquals(View.GONE, screen.get().findViewById<View>(R.id.statusMessage).visibility)
    }

    @Test fun withoutAnInvitationTheStartScreenAsksForTheLink() {
        val activity = launch(Intent(Intent.ACTION_MAIN)).get()
        settle()
        val instruction = activity.findViewById<ViewGroup>(R.id.enrollmentInstruction)
        assertEquals(View.VISIBLE, instruction.visibility)
        assertEquals(activity.getString(R.string.enrollment_link_required),
            instruction.children.filterIsInstance<TextView>().single().text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.statusMessage).visibility)
    }

    @Test fun aRunningCancellationIsRetainedAndAReplacementLinkIsRefused() {
        reservePendingAttempt(firstCode)
        EnrollmentTestStores.api = studyApi { _, _ -> throw IOException("offline") }
        val screen = launch(link(first, firstCode))
        settle()
        val activity = screen.get()
        assertEquals(activity.getString(R.string.cancel_pending_enrollment),
            activity.findViewById<TextView>(R.id.doneButton).text.toString())
        activity.findViewById<View>(R.id.doneButton).performClick()
        assertEquals("a recreated activity must also see the running cancellation", RecoveryKind.CANCELLING,
            (wizard(activity).submissionState.value as? EnrollmentScreen.Recovery)?.kind)
        screen.newIntent(link(second, secondCode))
        assertEquals(refusal(), status(activity))
        settle()
        assertEquals(refusal(), status(activity))
        assertEquals(firstCode, wizard(activity).pendingInvitation?.accessCode)
        EnrollmentTestStores.api = studyApi { _, _ -> throw ChronicleCallException("POST", "request", "", 410) }
        activity.findViewById<View>(R.id.doneButton).performClick()
        settle()
        assertPrefilled(activity, first, firstCode)
    }

    @Test fun reservationKeepsTheEntireUnicodeStudyTitle() {
        // The former 30-unit cut split the microscope's surrogate pair. Use the server's full title limit.
        val title = ("A".repeat(29) + "🔬 Estudio de sueño").padEnd(2000, 'ñ')
        val base = EnrollmentTestStores.enrollmentPreview()
        reservePendingAttempt(firstCode, base.copy(manifest = base.manifest.copy(studyTitle = title)))
        assertEquals(title, db.uploadServerDao().getAll().single().name)
    }

    private fun reservePendingAttempt(
        code: String,
        preview: EnrollmentPreviewResponse = EnrollmentTestStores.enrollmentPreview(),
    ) = onPersistenceWorker {
        val settings = preview.manifest.collectionSettings
        reserveEnrollment(context, EnrollmentSubmission(preview,
            validateEnrollmentModulePartition(settings, settings.effectiveEnabledSources(), emptySet(), emptySet()),
            preview.manifest.serverOrigin, code))
    }

    private fun assertPrefilled(activity: Enrollment, participant: String, code: String, message: Int? = null) {
        assertEquals(participant, field(activity, R.id.participantIdText))
        assertEquals(EnrollmentTestStores.enrollmentPreview().manifest.studyId.toString(), field(activity, R.id.studyIdText))
        assertEquals(code, (wizard(activity).step as WizardStep.Invited).accessCode)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.enrollmentInstruction).visibility)
        assertNotEquals(refusal(), status(activity))
        if (message != null) assertEquals(activity.getString(message), status(activity))
        assertTrue(activity.findViewById<View>(R.id.button).isEnabled)
    }

    private fun refusal() = context.getString(R.string.enrollment_finish_current_first)
    private fun status(activity: Activity) = activity.findViewById<TextView>(R.id.statusMessage).text.toString()
    private fun field(activity: Activity, id: Int) = activity.findViewById<TextView>(id).text.toString()
    private fun wizard(activity: Enrollment) = ViewModelProvider(activity)[Enrollment.WizardState::class.java]

    private fun link(participant: String, code: String) = Intent(context, Enrollment::class.java)
        .setAction(Intent.ACTION_VIEW).setData(Uri.parse(
            "chronicle://enroll?studyId=${EnrollmentTestStores.enrollmentPreview().manifest.studyId}" +
                "&participantId=$participant&serverUrl=${Uri.encode(EnrollmentTestStores.TEST_SERVER_URL)}#accessCode=$code"))

    private fun launch(intent: Intent) = controller(intent).also { it.setup() }

    private fun controller(intent: Intent): ActivityController<Enrollment> {
        val executor = object : PausedExecutorService() {
            override fun shutdown() {
                runAll()
                super.shutdown()
            }
        }.also(executors::add)
        val controller = ActivityController.of(Enrollment(executor), intent).also(controllers::add)
        ViewModelProvider(controller.get(), viewModelFactory {
            initializer { Enrollment.WizardState(executor.asCoroutineDispatcher()) }
        })[Enrollment.WizardState::class.java]
        return controller
    }

    private fun settle() {
        do {
            // Enrollment work runs off the main thread, as the production executor does.
            onPersistenceWorker { executors.forEach { it.runAll() } }
            shadowOf(Looper.getMainLooper()).idle()
        } while (executors.any { it.hasQueuedTasks() })
    }
}
