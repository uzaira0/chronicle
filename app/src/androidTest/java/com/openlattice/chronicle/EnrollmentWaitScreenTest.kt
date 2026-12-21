package com.openlattice.chronicle

import android.graphics.Bitmap
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The enrollment wait on a real device, run once with animations on and once with them off (18 Dec: with
 * animations off the spinner froze into a circular arrow under the form, with no text, for 25 s). Each run
 * saves its screens under the app's external files folder, `enrollment-wait/`, for review.
 */
@RunWith(AndroidJUnit4::class)
class EnrollmentWaitScreenTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Before
    fun setUp() {
        AppTestState.resetPrefs()
        AppTestState.clearMutableTables()
    }

    @Test
    fun theWaitShowsItsStepAndCountsSeconds() {
        val context = AppTestState.context
        val animations = if (Settings.Global.getFloat(context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f) "animations-off" else "animations-on"
        val language = context.resources.configuration.locales[0].language
        ActivityScenario.launch(Enrollment::class.java).use { scenario ->
            awaitTrue { scenario.read { it.findViewById<View>(R.id.button).isEnabled } }
            val started = SystemClock.elapsedRealtime()
            scenario.onActivity {
                ViewModelProvider(it)[Enrollment.WizardState::class.java].submissionState.value =
                    EnrollmentScreen.Submitting(startedAt = started)
            }
            val first = awaitText(scenario, R.id.enrollmentElapsed) { it.isNotEmpty() }
            SystemClock.sleep(3_000)
            val later = awaitText(scenario, R.id.enrollmentElapsed) { it.isNotEmpty() }
            assertNotEquals("the seconds line must move without animation", first, later)
            assertEquals(context.getString(R.string.orientation_step_line, context.getString(R.string.enrolling_step_sending),
                context.getString(R.string.orientation_step, 1, 2)), scenario.read { text(it, R.id.enrollmentWaitStep) })
            assertTrue(scenario.read { listOf(R.id.button, R.id.doneButton).none { id -> it.findViewById<View>(id).isShown } })
            capture("sending-$language-$animations")
            scenario.onActivity {
                ViewModelProvider(it)[Enrollment.WizardState::class.java].submissionState.value =
                    EnrollmentScreen.Submitting(step = EnrollmentStep.SETTING_UP, startedAt = started)
            }
            awaitText(scenario, R.id.enrollmentWaitStep) { it.contains(context.getString(R.string.enrolling_step_setting_up)) }
            SystemClock.sleep(1_200)
            capture("setting-up-$language-$animations")
        }
    }

    private fun <T> ActivityScenario<Enrollment>.read(block: (Enrollment) -> T): T {
        // onActivity runs the block on the main thread and returns after it; the list keeps a nullable T typed.
        val values = ArrayList<T>(1)
        onActivity { values += block(it) }
        return values.single()
    }

    private fun text(activity: Enrollment, id: Int) = activity.findViewById<TextView>(id).text.toString()

    private fun awaitText(scenario: ActivityScenario<Enrollment>, id: Int, accept: (String) -> Boolean): String {
        var seen = ""
        awaitTrue { seen = scenario.read { text(it, id) }; accept(seen) }
        return seen
    }

    private fun awaitTrue(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "screen did not settle" }
            SystemClock.sleep(100)
        }
    }

    private fun capture(name: String) {
        instrumentation.waitForIdleSync()
        val folder = File(AppTestState.context.getExternalFilesDir(null), "enrollment-wait").apply { mkdirs() }
        val shot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        File(folder, "$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
