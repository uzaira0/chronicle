package com.openlattice.chronicle.collection.identification

import android.app.AppOpsManager
import android.app.Application
import android.app.NotificationManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.UserManager
import android.widget.Button
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.R
import com.openlattice.chronicle.UserIdentificationActivity
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.audit.citedRevision
import com.openlattice.chronicle.audit.studyApi
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.receivers.lifecycle.UnlockDeviceReceiver
import com.openlattice.chronicle.services.notifications.IDENTIFY_USER_CHANNEL_ID
import com.openlattice.chronicle.services.upload.UploadWorkerDelegate
import com.openlattice.chronicle.services.upload.decodedUploadBody
import com.openlattice.chronicle.services.upload.uploadedBodyBytes
import com.openlattice.chronicle.services.usage.UsageModuleCollectionDelegate
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.ui.awaitDashboardUi
import com.openlattice.chronicle.utils.Utils
import java.io.File
import java.time.Instant
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowUsageStatsManager
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * The shared-phone prompt an unlock posts is tapped and answered through the real Activity; each answer is stored as a
 * Shared Device Use span covering the usage that follows it, and the uploaded usage rows carry no answer. With CHRONICLE_ANDROID_IDENTITY_DIR set,
 * the uploaded bodies are written there for the backend ingestion/export half.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class IdentityLabelUploadJourneyTest {
    private companion object {
        /** Read by the server-side AndroidReplayTest; every other file in the directory is an uploaded body. */
        const val EXPECTED_TIMES = "expected-times.json"
    }

    @get:Rule val workManagerRule = WorkManagerRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val notifications = app.getSystemService(NotificationManager::class.java)
    private val uploaded = mutableListOf<ByteArray>()
    /** The instant each package was fed to the usage poller: the consumer checks the export against these, not the bytes. */
    private val fed = linkedMapOf<String, Long>()
    private val unlockReceiver = UnlockDeviceReceiver()

    @Before fun setUp() {
        onPersistenceWorker {
            AuditStores.install(app, enrolled = true)
            ResearchPersistenceGate.initialize(app)
        }
        app.registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_PRESENT), Context.RECEIVER_EXPORTED)
        Utils.createNotificationChannel(app)
        shadowOf(app.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS,
            app.applicationInfo.uid, app.packageName, AppOpsManager.MODE_ALLOWED)
        shadowOf(app.getSystemService(UserManager::class.java)).setUserUnlocked(true)
    }

    @After fun tearDown() = onPersistenceWorker {
        app.unregisterReceiver(unlockReceiver)
        ChronicleDb.getInstance(app).close()
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
    }

    /** An unlock posts the prompt; tapping it opens the real Activity, where [button] is pressed (null: ignored). */
    private fun unlockAndAnswer(button: Int?) {
        notifications.cancelAll()
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        app.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT))
        awaitDashboardUi { shadowOf(notifications).allNotifications.any { it.channelId == IDENTIFY_USER_CHANNEL_ID } }
        val prompt = shadowOf(notifications).allNotifications.single { it.channelId == IDENTIFY_USER_CHANNEL_ID }
        if (button == null) return
        val tapped = shadowOf(prompt.contentIntent).savedIntent
        val controller = Robolectric.buildActivity(UserIdentificationActivity::class.java, tapped).setup()
        try {
            controller.get().findViewById<Button>(button).performClick()
            awaitDashboardUi { controller.get().isFinishing }
        } finally { controller.pause().stop().destroy() }
    }

    /** One foreground app at the current instant, strictly after whatever came before. */
    private fun use(app: String): Long {
        // The usage poll reads the host wall clock, which advancing SystemClock does not move: real time must pass so
        // the row is after what came before and before the poll's exclusive end.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        Thread.sleep(2)
        val at = System.currentTimeMillis()
        shadowOf(this.app.getSystemService(UsageStatsManager::class.java)).addEvent(ShadowUsageStatsManager.EventBuilder
            .buildEvent().setPackage(app).setClass("$app.Main").setEventType(UsageEvents.Event.ACTIVITY_RESUMED)
            .setTimeStamp(at).build())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
        Thread.sleep(2)
        fed[app] = at
        return at
    }

    /** Polls usage and uploads it through the production paths; returns the uploaded usage rows by package. */
    private fun pollAndUpload(): Map<String, ChronicleUsageEvent> {
        onPersistenceWorker { UsageModuleCollectionDelegate(app).execute() }
        val owner = ChronicleDb.getInstance(app).uploadServerDao().getConfiguredServer()!!
        val sent = mutableListOf<ChronicleUsageEvent>()
        EnrollmentTestStores.installApi(studyApi { method, args ->
            check(method == "uploadAndroidUsageEventData") { method }
            assertEquals(owner.studyId, args!![0].toString())
            assertEquals(owner.participantId, args[1])
            uploaded += uploadedBodyBytes(args[3])
            val rows = decodedUploadBody<ChronicleData>(args[3]).filterIsInstance<ChronicleUsageEvent>()
            sent += rows
            UploadReceipt(rows.mapNotNullTo(linkedSetOf()) { it.clientEventId }, emptySet(), citedRevision(args))
        }).use { assertEquals(0, onPersistenceWorker { UploadWorkerDelegate(app, ChronicleDb.getInstance(app)).execute() }) }
        return sent.filter { it.appPackageName.startsWith("example.") && it.interactionType == "Activity Resumed" }
            .associateBy { it.appPackageName }
    }

    @Test fun eachAnswerIsASpanCoveringTheUsageAfterIt() {
        unlockAndAnswer(R.id.participant_user_btn)
        use("example.participant")
        unlockAndAnswer(R.id.someone_else_user_btn)
        use("example.other")
        unlockAndAnswer(R.id.participant_user_btn)
        use("example.back")
        unlockAndAnswer(null)
        use("example.unanswered")

        val rows = pollAndUpload()

        // Contract section 2: usage rows carry no answer and no activity class; each answer is its own Shared Device
        // Use row, a span from the answer until the screen turned off or the next answer.
        assertEquals(fed.keys, rows.keys)
        uploaded.forEach { body -> org.junit.Assert.assertFalse(String(body).contains("\"user\"")) }
        org.junit.Assert.assertTrue(rows.values.all { it.serviceClass == null })
        val spans = ChronicleDb.getInstance(app).openHelper.readableDatabase
            .query("SELECT answer, appliesFrom, appliesUntil FROM shared_device_use_samples ORDER BY answeredAt").use { cursor ->
                generateSequence { if (cursor.moveToNext()) Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2)) else null }.toList()
            }
        assertEquals(listOf("Study Participant", "Someone Else", "Study Participant"), spans.map { it.first })
        spans.forEach { (_, from, until) -> org.junit.Assert.assertTrue("$from < $until", Instant.parse(from) < Instant.parse(until)) }
        // Each package was used inside the span of the answer given just before it.
        listOf("example.participant", "example.other", "example.back").forEachIndexed { index, pkg ->
            val at = Instant.ofEpochMilli(fed.getValue(pkg))
            org.junit.Assert.assertTrue(pkg, Instant.parse(spans[index].second) <= at && at < Instant.parse(spans[index].third))
        }
        assertEquals("each event keeps the instant it happened", fed, rows.mapValues { it.value.timestamp.toInstant().toEpochMilli() })
        System.getenv("CHRONICLE_ANDROID_IDENTITY_DIR")?.let(::File)?.let { dir ->
            dir.mkdirs()
            uploaded.forEachIndexed { index, body -> File(dir, "usage-$index.json").writeBytes(body) }
            File(dir, EXPECTED_TIMES).writeText(JSONObject(fed.mapValues { Instant.ofEpochMilli(it.value).toString() }).toString())
        }
    }
}
