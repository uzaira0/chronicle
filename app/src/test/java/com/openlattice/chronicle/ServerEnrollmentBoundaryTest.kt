package com.openlattice.chronicle

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.ui.awaitDashboardUi
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [EnrollmentTestStores.Database::class, EnrollmentTestStores.Preferences::class])
class ServerEnrollmentBoundaryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: ChronicleDb

    @Before fun setUp() {
        db = EnrollmentTestStores.install(context)
    }

    @After fun tearDown() { db.close() }

    /** Store builds (open and amazon) refuse the manual editor but keep Withdraw from study reachable. */
    @Test fun storeParticipantCanOnlyWithdrawFromAnExistingServer() {
        val add = Robolectric.buildActivity(ServerEnrollmentActivity::class.java).setup()
        assertTrue(add.get().isFinishing)
        add.destroy()

        val id = db.uploadServerDao().insert(UploadServerEntity(name = "study", url = "https://localhost",
            studyId = "11111111-1111-1111-1111-111111111111",
            participantId = "p1", sourceRandomDeviceId = "d1", apiKey = "key"))
        val controller = Robolectric.buildActivity(ServerEnrollmentActivity::class.java,
            Intent(context, ServerEnrollmentActivity::class.java).putExtra(ServerEnrollmentActivity.EXTRA_SERVER_ID, id)).setup()
        val activity = controller.get()
        try {
            awaitDashboardUi { activity.findViewById<EditText>(R.id.serverNameText).text.toString() == "study" }
            awaitDashboardUi { activity.findViewById<TextView>(R.id.statsText).text.isNotBlank() }
            assertFalse(activity.isFinishing)
            listOf(R.id.serverNameText, R.id.serverUrlText, R.id.serverStudyIdText,
                R.id.serverParticipantIdText).forEach {
                    val field = activity.findViewById<EditText>(it)
                    assertFalse(field.isEnabled)
                    assertTrue(field.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0)
                }
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.serverDeleteButton).visibility)
        } finally { controller.destroy() }
    }

    @Test fun enrollmentReadFailureDoesNotDescribeAWithdrawalAttempt() {
        db.close()
        db = EnrollmentTestStores.installUnreadable(context)
        val controller = Robolectric.buildActivity(ServerEnrollmentActivity::class.java,
            Intent(context, ServerEnrollmentActivity::class.java).putExtra(ServerEnrollmentActivity.EXTRA_SERVER_ID, 1L)).setup()
        try {
            val status = controller.get().findViewById<TextView>(R.id.serverStatusMessage)
            repeat(100) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                if (status.visibility != View.VISIBLE) Thread.sleep(20)
            }
            assertEquals(context.getString(R.string.server_load_failed), status.text.toString())
        } finally { controller.destroy() }
    }

    @Test fun serverAndHistoryReportAReadDeadlineWhileTheDatabaseWriterIsBusy() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer = thread(isDaemon = true) {
            db.runInTransaction {
                entered.countDown()
                release.await()
            }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            Robolectric.buildActivity(ServerEnrollmentActivity::class.java,
                Intent(context, ServerEnrollmentActivity::class.java)
                    .putExtra(ServerEnrollmentActivity.EXTRA_SERVER_ID, 1L)).setup().use { host ->
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
                val status = host.get().findViewById<TextView>(R.id.serverStatusMessage)
                val history = host.get().findViewById<TextView>(R.id.statsText)
                awaitDashboardUi {
                    status.visibility == View.VISIBLE &&
                        status.text.toString() == context.getString(R.string.server_load_failed) &&
                        history.text.toString() == context.getString(R.string.server_upload_history_failed)
                }
            }
        } finally {
            release.countDown()
            writer.join(5_000)
        }
    }
}
