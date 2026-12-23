package com.openlattice.chronicle

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ApplicationProvider
import android.widget.RadioGroup
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.identification.DeviceUser
import com.openlattice.chronicle.collection.identification.SharedDeviceUseSpans
import com.openlattice.chronicle.services.notifications.SharedDevicePromptOutcomes
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.StorageAdmission
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UserQueueEntry
import com.openlattice.chronicle.ui.SettingsHomeFragment
import com.openlattice.chronicle.ui.awaitDashboardUi
import com.openlattice.chronicle.utils.Utils
import kotlinx.coroutines.Job
import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import org.robolectric.shadows.ShadowSystemClock

/**
 * A phone running in Spanish shows Spanish device-user choices but stores, uploads and exports the English
 * values ("Study Participant", "Someone Else", "Not set"). A phone still holding a value an older release
 * wrote ("Target child") shows the matching choice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], qualifiers = "es")
class DeviceUserSpanishTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    class Host : AppCompatActivity() {
        override fun onCreate(state: Bundle?) { setTheme(R.style.AppTheme); super.onCreate(state) }
    }
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun install() {
        AuditStores.install(context, enrolled = true)
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
        StorageAdmission.clear(context)
        onPersistenceWorker { ResearchPersistenceGate.initialize(context) }
        // The settings choices unlock only while the identify-user prompt can reach the participant.
        Utils.createNotificationChannel(context)
    }

    private fun queuedUsers() = ChronicleDb.getInstance(context).userQueueEntryData().getUserTimestamps().map { it.user }

    @Test fun unlockPromptShowsSpanishAndStoresEnglish() {
        for ((button, stored, shown) in listOf(
            Triple(R.id.participant_user_btn, "Study Participant", "Participante del estudio"),
            Triple(R.id.someone_else_user_btn, "Someone Else", "Otra persona"),
        )) {
            install()
            val controller = Robolectric.buildActivity(UserIdentificationActivity::class.java).setup()
            val activity = controller.get()
            try {
                val view = activity.findViewById<Button>(button)
                view.performClick()
                awaitDashboardUi { activity.isFinishing }
                assertEquals(stored, EnrollmentSettings(context).getCurrentUser())
                assertEquals(listOf(stored), queuedUsers())
                assertEquals(shown, view.text.toString())
                assertEquals("El usuario del dispositivo se ha establecido como \"$shown\"", ShadowToast.getTextOfLatestToast())
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun settingsChoicesShowSpanishAndStoreEnglish() {
        install()
        val controller = Robolectric.buildActivity(Host::class.java).create()
        val fragment = SettingsHomeFragment()
        controller.get().supportFragmentManager.beginTransaction().replace(android.R.id.content, fragment).commitNow()
        controller.start().resume()
        try {
            val group = fragment.requireView().findViewById<RadioGroup>(R.id.deviceUserGroup)
            val panel = fragment.requireView().findViewById<View>(R.id.deviceUserPanel)
            for ((button, stored, shown) in listOf(
                Triple(R.id.deviceUserParticipant, "Study Participant", "Participante del estudio"),
                Triple(R.id.deviceUserSomeoneElse, "Someone Else", "Otra persona"),
                Triple(R.id.deviceUserUnset, "Not set", "Sin definir"),
            )) {
                val view = group.findViewById<Button>(button)
                // The choice is on screen only once the refresh shows the panel.
                awaitDashboardUi { panel.visibility == View.VISIBLE }
                view.performClick()
                awaitDashboardUi { EnrollmentSettings(context).getCurrentUser() == stored }
                assertEquals(stored, queuedUsers().first())
                assertEquals(shown, view.text.toString())
                // Reopening the screen maps the stored English value back to the same choice.
                controller.pause().resume()
                awaitDashboardUi { panel.visibility == View.VISIBLE && group.checkedRadioButtonId == button }
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun failedSettingsAnswerRestoresTheSavedChoiceAndAllowsTheSameButtonToRetry() {
        install()
        val controller = Robolectric.buildActivity(Host::class.java).create()
        controller.get().supportFragmentManager.beginTransaction()
            .replace(android.R.id.content, SettingsHomeFragment()).commitNow()
        controller.start().resume().visible()
        try {
            val host = controller.get()
            settledGroup(host).findViewById<Button>(R.id.deviceUserParticipant).performClick()
            assertEquals(R.id.deviceUserParticipant, settledGroup(host).checkedRadioButtonId)
            val outcomes = SharedDevicePromptOutcomes.of(context)
            val shownAt = System.currentTimeMillis()
            outcomes.shown(shownAt)
            val sql = ChronicleDb.getInstance(context).openHelper.writableDatabase
            sql.execSQL("""
                CREATE TRIGGER refuse_choice BEFORE INSERT ON userQueue
                BEGIN SELECT RAISE(ABORT, 'synthetic'); END
            """.trimIndent())
            val choice = settledGroup(host).findViewById<Button>(R.id.deviceUserSomeoneElse)
            choice.performClick()
            awaitDashboardUi { ShadowToast.getTextOfLatestToast() == context.getString(R.string.user_save_failed) }
            assertEquals(R.id.deviceUserParticipant, settledGroup(host).checkedRadioButtonId)
            assertEquals(listOf(DeviceUser.STUDY_PARTICIPANT.stored), queuedUsers())
            assertEquals(shownAt, outcomes.openPromptShownAt())
            sql.execSQL("DROP TRIGGER refuse_choice")
            choice.performClick()
            assertEquals(R.id.deviceUserSomeoneElse, settledGroup(host).checkedRadioButtonId)
            assertEquals(DeviceUser.SOMEONE_ELSE.stored, queuedUsers().first())
            assertEquals(null, outcomes.openPromptShownAt())
        } finally { controller.pause().stop().destroy() }
    }

    private fun settledGroup(host: Host): RadioGroup {
        val fragment = host.supportFragmentManager.findFragmentById(android.R.id.content) as SettingsHomeFragment
        val panel = fragment.requireView().findViewById<View>(R.id.deviceUserPanel)
        val work = checkNotNull(fragment.viewLifecycleOwner.lifecycleScope.coroutineContext[Job])
        awaitDashboardUi { panel.visibility == View.VISIBLE && work.children.none { it.isActive } }
        return fragment.requireView().findViewById(R.id.deviceUserGroup)
    }

    private fun answerUnlock(button: Int) {
        SharedDevicePromptOutcomes.of(context).shown(System.currentTimeMillis() - 1_000)
        val prompt = Robolectric.buildActivity(UserIdentificationActivity::class.java).setup()
        try {
            val choice = prompt.get().findViewById<Button>(button)
            awaitDashboardUi { choice.isEnabled }
            choice.performClick()
            awaitDashboardUi { prompt.get().isFinishing }
        } finally { prompt.pause().stop().destroy() }
    }

    @Test fun restoringSettingsDoesNotRecordAnotherAnswerAfterAnUnlock() {
        install()
        val controller = Robolectric.buildActivity(Host::class.java).create()
        controller.get().supportFragmentManager.beginTransaction()
            .replace(android.R.id.content, SettingsHomeFragment()).commitNow()
        controller.start().resume().visible()
        try {
            settledGroup(controller.get())
            val spans = SharedDeviceUseSpans.of(context)
            for ((prompt, button, user) in listOf(
                Triple(R.id.participant_user_btn, R.id.deviceUserParticipant, DeviceUser.STUDY_PARTICIPANT),
                Triple(R.id.someone_else_user_btn, R.id.deviceUserSomeoneElse, DeviceUser.SOMEONE_ELSE),
            )) {
                // An unlock prompt answers while Settings is paused, then a locale change recreates it.
                controller.pause()
                answerUnlock(prompt)
                val original = onPersistenceWorker { checkNotNull(spans.open()) }
                assertEquals(user.stored, original.answer)
                val history = queuedUsers()
                controller.resume()
                assertEquals(button, settledGroup(controller.get()).checkedRadioButtonId)
                assertEquals(original, onPersistenceWorker { spans.open() })
                controller.recreate()
                val restored = settledGroup(controller.get())
                assertEquals(button, restored.checkedRadioButtonId)
                assertEquals(original, onPersistenceWorker { spans.open() })
                restored.findViewById<Button>(button).performClick()
                settledGroup(controller.get())
                assertEquals(history, queuedUsers())
                assertEquals(original, onPersistenceWorker { spans.open() })
            }
            settledGroup(controller.get()).findViewById<Button>(R.id.deviceUserParticipant).performClick()
            settledGroup(controller.get())
            assertEquals(DeviceUser.STUDY_PARTICIPANT.stored, onPersistenceWorker { spans.open()?.answer })
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun sharedUseKeepsItsActualDurationAcrossWallClockChanges() {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        install()
        val db = ChronicleDb.getInstance(context)
        for (step in listOf(-86_400_000L, 86_400_000L)) {
            val at = System.currentTimeMillis()
            val id = onPersistenceWorker {
                val spans = SharedDeviceUseSpans.of(context)
                val scope = checkNotNull(ResearchPersistenceGate.observationScope(context, AndroidCollectionSource.USER_IDENTIFICATION))
                check(scope.admits(at)) { "time=$at floor=${scope.floorMillis}" }
                spans.answered(DeviceUser.SOMEONE_ELSE, at, at)
                val answer = checkNotNull(spans.open())
                assertEquals(7, answer.boot)
                assertEquals(SystemClock.elapsedRealtime(), answer.elapsedAtAnswer)
                answer.id
            }
            ShadowSystemClock.advanceBy(Duration.ofSeconds(12))
            onPersistenceWorker {
                SharedDeviceUseSpans.of(context).screenOff(at + 12_000 + step)
            }
            val saved = db.sharedDeviceUseSampleDao().getByIds(listOf(id)).single()
            assertEquals(Instant.ofEpochMilli(at), Instant.parse(saved.appliesFrom))
            assertEquals(Instant.ofEpochMilli(at + 12_000), Instant.parse(saved.appliesUntil))
        }
    }

    @Test fun missedScreenOffUsesTheClockFrameOfTheUsageLog() {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 7)
        install()
        val at = System.currentTimeMillis()
        val jump = 86_400_000L
        val spans = SharedDeviceUseSpans(context, firstScreenOffAfter = { from, until ->
            assertEquals(at + jump, from)
            assertEquals(at + jump + 12_000, until)
            at + jump + 5_000
        })
        val id = onPersistenceWorker {
            spans.answered(DeviceUser.STUDY_PARTICIPANT, at, at)
            checkNotNull(spans.open()).id
        }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(12))
        onPersistenceWorker { spans.closeMissed(at + jump + 12_000) }
        val saved = ChronicleDb.getInstance(context).sharedDeviceUseSampleDao().getByIds(listOf(id)).single()
        assertEquals(Instant.ofEpochMilli(at + 5_000), Instant.parse(saved.appliesUntil))
    }

    @Test fun legacyStoredValueShowsTheMatchingChoice() {
        install()
        ChronicleDb.getInstance(context).userQueueEntryData()
            .insertEntries(listOf(UserQueueEntry(System.currentTimeMillis(), "Target child")))
        assertEquals("Study Participant", EnrollmentSettings(context).getCurrentUser())
        val controller = Robolectric.buildActivity(Host::class.java).create()
        val fragment = SettingsHomeFragment()
        controller.get().supportFragmentManager.beginTransaction().replace(android.R.id.content, fragment).commitNow()
        controller.start().resume()
        try {
            val group = fragment.requireView().findViewById<RadioGroup>(R.id.deviceUserGroup)
            awaitDashboardUi { group.checkedRadioButtonId == R.id.deviceUserParticipant }
        } finally { controller.pause().stop().destroy() }
    }
}
