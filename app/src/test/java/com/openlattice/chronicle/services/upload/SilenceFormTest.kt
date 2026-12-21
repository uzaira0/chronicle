package com.openlattice.chronicle.services.upload

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.R
import com.openlattice.chronicle.SilenceFormActivity
import com.openlattice.chronicle.ui.awaitDashboardUi
import com.openlattice.chronicle.audit.studyApi
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.state.StudyPhoneSettings
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.preferences.EncryptedPrefsHelper
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.preferences.SecurePreferencesUnavailableException
import com.openlattice.chronicle.serialization.ChronicleCallException
import com.openlattice.chronicle.services.notifications.notificationContext
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.study.DeviceSharingAnswer
import com.openlattice.chronicle.study.SilenceFormAnswer
import com.openlattice.chronicle.study.SilenceReason
import com.openlattice.chronicle.time.ServerClock
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.shadows.ShadowToast
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The silence form (contract section 3, `silentAfterHours`): after the phone has delivered nothing for longer than the
 * study's length, one notification; its answer is saved and sent to POST .../silence-form.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SilenceFormTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val hour = TimeUnit.HOURS.toMillis(1)
    private val t0 = Instant.parse("2026-12-18T09:00:00Z").toEpochMilli()
    private val notifications get() = shadowOf(context.getSystemService(NotificationManager::class.java))

    @Before fun setUp() {
        EnrollmentTestStores.install(context, enrolled = true)
        onPersistenceWorker { ResearchPersistenceGate.initialize(context) }
        shadowOf(context as Application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun sharingChange(shared: Boolean, atMillis: Long): Boolean {
        DeviceSharingReporter.save(context, shared, ResearchPersistenceGate.currentOwnerKey(), atMillis)
        return DeviceSharingReporter.sendFromSettings(context)
    }

    private fun study(hours: Int?) = assertTrue(StudyPhoneSettings.save(context,
        AndroidCollectionSettings(CollectionSettings.CURRENT_VERSION, 1, emptyMap(), silentAfterHours = hours)))

    private fun posted() = notifications.allNotifications.filter {
        it.extras.getString(android.app.Notification.EXTRA_TITLE) == context.notificationContext().getString(R.string.silence_form_title)
    }

    private fun answering(result: () -> Any?, sent: MutableList<SilenceFormAnswer>) = EnrollmentTestStores.installApi(
        studyApi { method, args ->
            check(method == "recordSilenceForm") { method }
            sent += args!![5] as SilenceFormAnswer
            result()
        })

    @Test fun aStudyWithoutTheFormNeverAsks() {
        study(null)
        assertFalse(SilenceForm.checkSilence(context, t0))
        assertFalse(SilenceForm.checkSilence(context, t0 + 1_000 * hour))
        assertTrue(posted().isEmpty())
    }

    @Test fun aBlockedNotificationDoesNotConsumeTheSilenceOrOpenTheForm() {
        study(1)
        SilenceForm.delivered(context, t0)
        val app = shadowOf(context as Application)
        app.denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(SilenceForm.checkSilence(context, t0 + 2 * hour))
        assertNull(SilenceForm.silentSince(context))
        assertTrue(posted().isEmpty())

        app.grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(SilenceForm.checkSilence(context, t0 + 3 * hour))
        assertEquals(t0, SilenceForm.silentSince(context))
        assertEquals(1, posted().size)
        assertFalse(SilenceForm.checkSilence(context, t0 + 4 * hour))
    }

    @Test fun aSilenceLongerThanTheLengthAsksOnceAndTheAnswerIsSent() {
        study(24)
        assertFalse("the first check starts the count", SilenceForm.checkSilence(context, t0))
        assertFalse("exactly the length is not longer", SilenceForm.checkSilence(context, t0 + 24 * hour))
        assertTrue(SilenceForm.checkSilence(context, t0 + 25 * hour))
        assertEquals(1, posted().size)
        assertFalse("one notification per silence", SilenceForm.checkSilence(context, t0 + 30 * hour))
        assertEquals(t0, SilenceForm.silentSince(context))

        val sent = mutableListOf<SilenceFormAnswer>()
        answering({ Unit }, sent).use {
            assertEquals(SilenceForm.AnswerResult.SETTLED, SilenceForm.answer(context, SilenceReason.LOST, t0 + 31 * hour))
        }
        val answer = sent.single()
        assertEquals(SilenceReason.LOST, answer.reason)
        assertEquals(Instant.ofEpochMilli(t0), answer.silentSince.toInstant())
        assertEquals(Instant.ofEpochMilli(t0 + 31 * hour), answer.answeredAt.toInstant())
        assertNull("an answered silence closes the form", SilenceForm.silentSince(context))
        assertTrue("answering cancels the notification", posted().isEmpty())
        assertFalse("an answered silence is not asked about again", SilenceForm.checkSilence(context, t0 + 40 * hour))

        // An accepted upload ends the silence; the next one is asked about again, counted from that upload.
        SilenceForm.delivered(context, t0 + 41 * hour)
        assertFalse(SilenceForm.checkSilence(context, t0 + 60 * hour))
        assertTrue(SilenceForm.checkSilence(context, t0 + 66 * hour))
        assertEquals(t0 + 41 * hour, SilenceForm.silentSince(context))
    }

    @Test fun anAnswerTheServerDidNotTakeIsSentAtTheNextSyncOnce() {
        study(1)
        SilenceForm.delivered(context, t0)
        assertTrue(SilenceForm.checkSilence(context, t0 + 2 * hour))
        val sent = mutableListOf<SilenceFormAnswer>()
        answering({ throw IOException("offline") }, sent).use {
            assertEquals(SilenceForm.AnswerResult.PENDING, SilenceForm.answer(context, SilenceReason.WITH_SOMEONE_ELSE, t0 + 3 * hour))
        }
        assertNull(SilenceForm.silentSince(context))
        answering({ Unit }, sent).use {
            assertTrue(SilenceForm.send(context))
            assertTrue(SilenceForm.send(context))
        }
        assertEquals(2, sent.size)
        assertEquals(sent[0], sent[1])
        assertEquals(SilenceReason.WITH_SOMEONE_ELSE, sent[1].reason)
    }

    @Test fun pendingSilenceUsesProtectedStorageAndClearKeepsEnrollment() {
        study(1)
        SilenceForm.delivered(context, t0)
        assertTrue(SilenceForm.checkSilence(context, t0 + 2 * hour))
        val attempts = mutableListOf<SilenceFormAnswer>()
        answering({ throw IOException("offline") }, attempts).use {
            assertEquals(SilenceForm.AnswerResult.PENDING, SilenceForm.answer(context, SilenceReason.BROKEN, t0 + 3 * hour))
        }
        val secure = EncryptedPrefsHelper.getEncryptedPrefs(context)
        assertTrue(context.getSharedPreferences("chronicle_silence_form", Context.MODE_PRIVATE).all.isEmpty())
        assertTrue(secure.all.containsValue(attempts.single().formId))
        val participant = EnrollmentSettings(context).getParticipantId()
        assertTrue(participant.isNotEmpty())
        SilenceForm.clear(context)
        assertEquals(participant, EnrollmentSettings(context).getParticipantId())
        assertFalse(secure.all.containsValue(attempts.single().formId))
        assertFalse(secure.all.containsValue(SilenceReason.BROKEN.name))
        assertEquals(1, StudyPhoneSettings.silentAfterHours(context))
        assertTrue(SilenceForm.send(context))
    }

    @Test fun legacySilenceMigratesBeforeRetryWithOriginalIdentityAndTimes() {
        val legacy = context.getSharedPreferences("chronicle_silence_form", Context.MODE_PRIVATE)
        assertTrue(legacy.edit().putLong("last_delivery", t0).putLong("asked_for", t0)
            .putString("pending_form", "original").putLong("pending_silent_since", t0)
            .putLong("pending_answered_at", t0 + hour).putString("pending_reason", "LOST").commit())
        val sent = mutableListOf<SilenceFormAnswer>()
        answering({ throw IOException("offline") }, sent).use { assertFalse(SilenceForm.send(context)) }
        assertTrue(context.getSharedPreferences("chronicle_silence_form", Context.MODE_PRIVATE).all.isEmpty())
        assertTrue(EncryptedPrefsHelper.getEncryptedPrefs(context).all.containsValue("original"))
        answering({ Unit }, sent).use { repeat(2) { assertTrue(SilenceForm.send(context)) } }
        assertEquals(2, sent.size)
        assertEquals(sent.first(), sent.last())
        assertEquals("original", sent.first().formId)
        assertEquals(SilenceReason.LOST, sent.first().reason)
        assertEquals(Instant.ofEpochMilli(t0), sent.first().silentSince.toInstant())
        assertEquals(Instant.ofEpochMilli(t0 + hour), sent.first().answeredAt.toInstant())
        assertNull(SilenceForm.silentSince(context))
        val stale = context.getSharedPreferences("chronicle_silence_form", Context.MODE_PRIVATE)
        assertTrue(stale.edit().putString("pending_form", "original").putLong("asked_for", t0 + hour).commit())
        answering({ Unit }, sent).use { assertTrue(SilenceForm.send(context)) }
        assertEquals(2, sent.size)
        assertNull(SilenceForm.silentSince(context))
    }

    @Test fun erasureBeforeFirstReadDiscardsTheLegacyForm() {
        val legacy = context.getSharedPreferences("chronicle_silence_form", Context.MODE_PRIVATE)
        assertTrue(legacy.edit().putLong("asked_for", t0).commit())
        SilenceForm.clear(context)
        assertNull(SilenceForm.silentSince(context))
        assertTrue(context.getSharedPreferences("chronicle_silence_form", Context.MODE_PRIVATE).all.isEmpty())
    }

    @Test fun failedMigrationRetainsThePromptUntilStartupAndRecoveryClearsIt() {
        val legacy = context.getSharedPreferences("chronicle_silence_form", Context.MODE_PRIVATE)
        assertTrue(legacy.edit().putLong("asked_for", t0).putLong("last_delivery", t0 + hour).commit())
        val secure = checkNotNull(EnrollmentTestStores.prefs)
        EnrollmentTestStores.prefs = null
        try {
            org.junit.Assert.assertThrows(SecurePreferencesUnavailableException::class.java) { SilenceForm.migrate(context) }
            assertEquals(t0, legacy.getLong("asked_for", 0))
        } finally {
            EnrollmentTestStores.prefs = secure
        }
        onPersistenceWorker { ResearchPersistenceGate.initialize(context) }
        assertTrue(context.getSharedPreferences("chronicle_silence_form", Context.MODE_PRIVATE).all.isEmpty())
        assertEquals(t0, SilenceForm.silentSince(context))
        onPersistenceWorker {
            EnrollmentSettings.clearForLocalStoreRecovery(context)
            EnrollmentSettings(context).apply {
                setParticipantId("replacement")
                setParticipationStatus(ParticipationStatus.ENROLLED)
            }
        }
        assertNull(SilenceForm.silentSince(context))
        study(1)
        assertFalse(SilenceForm.checkSilence(context, t0 + 4 * hour))
        assertTrue(SilenceForm.checkSilence(context, t0 + 6 * hour))
        assertEquals(t0 + 4 * hour, SilenceForm.silentSince(context))
    }

    @Test fun aServerUpdateHoldDoesNotAskTheParticipantOrConsumeTheSilence() {
        study(1)
        SilenceForm.delivered(context, t0)
        val server = checkNotNull(exactActiveEnrollmentServer(context, ChronicleDb.getInstance(context)))
        try {
            val required = refusal(400, ServerRelease.SERVER_UPDATE_REQUIRED_CODE)
            assertTrue(ServerRelease.statusRefusedAsOlder(context, server, required))
            assertFalse(SilenceForm.checkSilence(context, t0 + 2 * hour))
            assertEquals(true, ServerRelease.note(context, server)?.older)
            assertNull(SilenceForm.silentSince(context))
            assertTrue(posted().isEmpty())

            ServerRelease.observe(server.url, ServerRelease.FLOOR)
            assertNull(ServerRelease.note(context, server))
            ServerRelease.observe(server.url, "2026.1.1")
            assertFalse(SilenceForm.checkSilence(context, t0 + 3 * hour))
            assertNull("the notification check must not create an upload hold", ServerRelease.note(context, server))
            ServerRelease.observe(server.url, ServerRelease.FLOOR)
            assertTrue(SilenceForm.checkSilence(context, t0 + 4 * hour))
            assertEquals(t0, SilenceForm.silentSince(context))
        } finally {
            ServerRelease.clear(context)
        }
    }

    @Test fun onlyAnExplicitAnswerRefusalEndsRetriesForThatAnswer() {
        study(1)
        SilenceForm.delivered(context, t0)
        assertTrue(SilenceForm.checkSilence(context, t0 + 2 * hour))
        val attempts = mutableListOf<String>()
        var response = refusal(503)
        EnrollmentTestStores.installApi(studyApi { method, _ ->
            attempts += method
            throw response
        }).use {
            assertEquals(SilenceForm.AnswerResult.PENDING, SilenceForm.answer(context, SilenceReason.LOST, t0 + 3 * hour))
            assertFalse(sharingChange(true, t0))
            for (retry in listOf(refusal(400, ServerRelease.SERVER_UPDATE_REQUIRED_CODE),
                refusal(401), refusal(403), refusal(409), refusal(429), refusal(503, "SILENCE_FORM_DISABLED"))) {
                response = retry
                assertFalse(SilenceForm.send(context))
                assertFalse(DeviceSharingReporter.send(context))
            }
            response = refusal(409, "SILENCE_FORM_DISABLED")
            assertTrue(SilenceForm.send(context))
            assertFalse(DeviceSharingReporter.send(context))
            response = refusal(400, UploadLimits.UPLOAD_ROW_REJECTED_CODE)
            assertTrue(DeviceSharingReporter.send(context))
            attempts.clear()
            assertTrue(SilenceForm.send(context))
            assertTrue(DeviceSharingReporter.send(context))
            assertTrue(attempts.isEmpty())
        }
        assertNull(SilenceForm.silentSince(context))
        assertEquals(true, EnrollmentSettings(context).getSharedDevice())
        assertTrue(EnrollmentSettings(context).pendingSharingAnswers().isEmpty())
    }

    @Test fun rejectingAnEarlierSharingAnswerLeavesANewerOnePending() {
        val settings = EnrollmentSettings(context)
        EnrollmentTestStores.installApi(studyApi { method, _ ->
            assertEquals("recordDeviceSharing", method)
            settings.setSharedDevice(false, pendingAt = t0 + 1)
            throw refusal(400, UploadLimits.UPLOAD_ROW_REJECTED_CODE)
        }).use { sharingChange(true, t0) }
        assertEquals(false, settings.getSharedDevice())
        assertEquals(t0 + 1, settings.pendingSharingAnswers().single().answeredAt.toInstant().toEpochMilli())
    }

    @Test fun aLaterSilenceCannotOverwriteAnUnsentAnswer() {
        study(1)
        SilenceForm.delivered(context, t0)
        assertTrue(SilenceForm.checkSilence(context, t0 + 2 * hour))
        val sent = mutableListOf<SilenceFormAnswer>()
        answering({ throw IOException("offline") }, sent).use {
            assertEquals(SilenceForm.AnswerResult.PENDING, SilenceForm.answer(context, SilenceReason.LOST, t0 + 3 * hour))
        }
        SilenceForm.delivered(context, t0 + 4 * hour)
        assertFalse(SilenceForm.checkSilence(context, t0 + 6 * hour))
        answering({ Unit }, sent).use { assertTrue(SilenceForm.send(context)) }
        assertEquals(sent.first(), sent.last())
        assertTrue(SilenceForm.checkSilence(context, t0 + 7 * hour))
        assertEquals(t0 + 4 * hour, SilenceForm.silentSince(context))
    }

    @Test fun offlineSharingChangesSurviveForwardAndBackwardClockStepsAndAPartialRetry() {
        val times = listOf(t0, t0 + 24 * hour, t0 - 24 * hour, t0 - 24 * hour)
        val values = listOf(true, false, true, false)
        EnrollmentTestStores.installApi(studyApi { _, _ -> throw IOException("offline") }).use {
            times.forEachIndexed { i, time -> assertFalse(sharingChange(values[i], time)) }
        }
        val sent = mutableListOf<DeviceSharingAnswer>()
        EnrollmentTestStores.installApi(studyApi { method, args ->
            assertEquals("recordDeviceSharing", method)
            sent += args!![5] as DeviceSharingAnswer
            if (sent.size == 2) throw IOException("lost response")
        }).use {
            assertFalse(DeviceSharingReporter.send(context))
            assertTrue(DeviceSharingReporter.send(context))
            assertTrue(DeviceSharingReporter.send(context))
        }
        val attempts = listOf(0, 1, 1, 2, 3)
        assertEquals(attempts.map(values::get), sent.map { it.sharedDevice })
        val ordered = listOf(t0, t0 + 24 * hour, t0 + 24 * hour + 1, t0 + 24 * hour + 2)
        assertEquals(attempts.map(ordered::get), sent.map { it.answeredAt.toInstant().toEpochMilli() })
        assertEquals(false, EnrollmentSettings(context).getSharedDevice())
        assertTrue(EnrollmentSettings(context).pendingSharingAnswers().isEmpty())
    }

    @Test fun sharingWireTimesStayDistinctAfterTheQueueDrainsUntilANewEnrollment() {
        val sent = mutableListOf<DeviceSharingAnswer>()
        EnrollmentTestStores.installApi(studyApi { _, args ->
            sent += args!![5] as DeviceSharingAnswer
        }).use {
            assertTrue(sharingChange(true, t0))
            assertTrue(sharingChange(false, t0))
            assertTrue(sharingChange(true, t0 - hour))
            EnrollmentSettings(context).setSharedDevice(false, pendingAt = null)
            assertTrue(sharingChange(true, t0 - hour))
        }
        assertEquals(listOf(t0, t0 + 1, t0 + 2, t0 - hour), sent.map { it.answeredAt.toInstant().toEpochMilli() })
    }

    @Test fun anOlderOpenScreenCannotAnswerALaterSilence() {
        study(1)
        SilenceForm.delivered(context, t0)
        assertTrue(SilenceForm.checkSilence(context, t0 + 2 * hour))
        SilenceForm.delivered(context, t0 + 3 * hour)
        assertTrue(SilenceForm.checkSilence(context, t0 + 5 * hour))
        val sent = mutableListOf<SilenceFormAnswer>()
        answering({ Unit }, sent).use {
            SilenceForm.answer(context, SilenceReason.LOST, t0 + 6 * hour, expectedSince = t0)
            assertTrue(sent.isEmpty())
            assertEquals(t0 + 3 * hour, SilenceForm.silentSince(context))
            SilenceForm.answer(context, SilenceReason.BROKEN, t0 + 7 * hour, expectedSince = t0 + 3 * hour)
        }
        assertEquals(SilenceReason.BROKEN, sent.single().reason)
    }

    @Test fun aStaleSilenceScreenNeverConfirmsAnUnsavedAnswer() {
        study(1)
        SilenceForm.delivered(context, t0)
        assertTrue(SilenceForm.checkSilence(context, t0 + 2 * hour))
        val screen = Robolectric.buildActivity(SilenceFormActivity::class.java).setup()
        try {
            val button = screen.get().findViewById<android.widget.Button>(R.id.silence_lost_btn)
            awaitDashboardUi { button.isEnabled }
            SilenceForm.delivered(context, t0 + 3 * hour)
            assertTrue(SilenceForm.checkSilence(context, t0 + 5 * hour))
            button.performClick()
            awaitDashboardUi { screen.get().isFinishing }
            assertFalse(ShadowToast.getTextOfLatestToast() == context.getString(R.string.silence_form_thanks))
            assertEquals(t0 + 3 * hour, SilenceForm.silentSince(context))
        } finally {
            screen.pause().stop().destroy()
        }
    }

    @Test fun firstCalibrationRetiresAFutureFloorWithoutRewritingAnAttempt() {
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
        val sent = mutableListOf<DeviceSharingAnswer>()
        EnrollmentTestStores.installApi(studyApi { _, args ->
            sent += args!![5] as DeviceSharingAnswer
            if (sent.size == 1) throw IOException("unknown delivery")
        }).use {
            assertFalse(sharingChange(true, t0 + 24 * hour))
            val elapsed = SystemClock.elapsedRealtime()
            ServerClock.of(context).measure(Instant.ofEpochMilli(t0), elapsed, elapsed)
            assertTrue(sharingChange(false, t0))
            assertTrue(sharingChange(true, t0))
            assertTrue(sharingChange(false, t0))
        }
        assertEquals(sent[0], sent[1])
        assertEquals(listOf(t0, t0 + 1, t0 + 2), sent.drop(2).map { it.answeredAt.toInstant().toEpochMilli() })
    }

    @Test fun calibratedAnswersAreNotPinnedToARefusedFutureAnswer() {
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
        EnrollmentTestStores.installApi(studyApi { _, _ -> throw refusal(400, UploadLimits.UPLOAD_ROW_REJECTED_CODE) }).use {
            assertTrue(sharingChange(true, t0 + 24 * hour))
        }
        assertTrue(EnrollmentSettings(context).pendingSharingAnswers().isEmpty())
        val elapsed = SystemClock.elapsedRealtime()
        ServerClock.of(context).measure(Instant.ofEpochMilli(t0), elapsed, elapsed)
        EnrollmentTestStores.installApi(studyApi { _, _ -> throw IOException("offline") }).use {
            assertFalse(sharingChange(false, t0))
        }
        assertEquals(t0, EnrollmentSettings(context).pendingSharingAnswers().single().answeredAt.toInstant().toEpochMilli())
    }

    @Test fun aPendingAnswerFromAnOlderBuildPrecedesTheNextChange() {
        val legacy = checkNotNull(EnrollmentTestStores.prefs)
        assertTrue(legacy.edit().putBoolean("shared_device", true).putLong("shared_device_pending_at", t0).commit())
        val sent = mutableListOf<DeviceSharingAnswer>()
        EnrollmentTestStores.installApi(studyApi { _, args ->
            sent += args!![5] as DeviceSharingAnswer
        }).use { assertTrue(sharingChange(false, t0 + 1)) }
        assertEquals(listOf(true, false), sent.map { it.sharedDevice })
        assertEquals(listOf(t0, t0 + 1), sent.map { it.answeredAt.toInstant().toEpochMilli() })
        assertFalse(legacy.contains("shared_device_pending_at"))
    }

    @Test fun silenceUsesTheMeasuredClockWhenTheWallClockIsFastOrSlow() {
        study(1)
        val elapsed = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        val clock = ServerClock.of(context)
        clock.measure(Instant.ofEpochMilli(wall - 24 * hour), elapsed, elapsed)
        SilenceForm.delivered(context)
        assertFalse(SilenceForm.checkSilence(context, wall - 23 * hour))
        assertTrue(SilenceForm.checkSilence(context, wall - 22 * hour))
        val sent = mutableListOf<SilenceFormAnswer>()
        clock.measure(Instant.ofEpochMilli(wall + 24 * hour), elapsed, elapsed)
        answering({ Unit }, sent).use { assertEquals(SilenceForm.AnswerResult.SETTLED, SilenceForm.answer(context, SilenceReason.BROKEN)) }
        assertEquals(wall + 24 * hour, sent.single().answeredAt.toInstant().toEpochMilli())
    }

    private fun refusal(status: Int, code: String? = null) =
        ChronicleCallException("POST", "request", code?.let { """{"code":"$it"}""" } ?: "{}", status)

    @Test fun theFormOffersOffLostBrokenAndWithSomeoneElse() {
        assertEquals(listOf(SilenceReason.PHONE_OFF, SilenceReason.LOST, SilenceReason.BROKEN, SilenceReason.WITH_SOMEONE_ELSE),
            SilenceForm.REASONS)
    }

    @Test fun clearingTheEnrollmentForgetsTheFormAndTheStudySettings() {
        study(1)
        SilenceForm.delivered(context, t0)
        assertTrue(SilenceForm.checkSilence(context, t0 + 2 * hour))
        SilenceForm.clear(context)
        StudyPhoneSettings.clear(context)
        assertNull(SilenceForm.silentSince(context))
        assertNull(StudyPhoneSettings.silentAfterHours(context))
        assertTrue(posted().isEmpty())
        assertFalse(SilenceForm.checkSilence(context, t0 + 100 * hour))
    }
}
