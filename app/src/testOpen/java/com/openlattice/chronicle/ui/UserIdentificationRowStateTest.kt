package com.openlattice.chronicle.ui

import android.Manifest
import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.materialswitch.MaterialSwitch
import com.openlattice.chronicle.MainActivity
import com.openlattice.chronicle.R
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.CollectionConsentCopy
import com.openlattice.chronicle.collection.state.CollectionLoopStore
import com.openlattice.chronicle.collection.state.CollectionModuleState
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.preferences.EncryptedPrefsHelper
import com.openlattice.chronicle.preferences.IDENTIFY_USER
import com.openlattice.chronicle.preferences.SHARED_DEVICE
import com.openlattice.chronicle.utils.Utils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Data Sharing's user-identification row says what Settings' Identify device user switch and the unlock prompt
 * actually do: "collecting" only while the switch is on and the prompt can be shown, otherwise what to turn on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class UserIdentificationRowStateTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test fun switchOnAndPromptsAllowedReadsCollecting() =
        assertRowStatus(identify = true, notifications = true, app.getString(R.string.ds_status_on))

    @Test fun switchOffInSettingsShowsConsentAndLinksToThePrerequisite() =
        assertRowStatus(identify = false, notifications = true, app.getString(R.string.cap_identify_off), blocked = true)

    @Test fun notificationsBlockedReadsPaused() =
        assertRowStatus(identify = true, notifications = false, app.getString(R.string.cap_identify_paused), blocked = true)

    @Test fun unavailableSourcesHaveNoSwitchAndAreCountedSeparately() {
        AuditStores.install(app, enrolled = true)
        val module = AndroidCollectionSource.ACCESSIBILITY_INTERACTION
        val state = CollectionModuleState.initial(module).copy(unavailable = true, appliedVersion = 8)
        val requiredModule = AndroidCollectionSource.AUDIO_ACTIVITY
        val required = CollectionModuleState.initial(requiredModule).copy(unavailable = true, requiredApplied = true, appliedVersion = 8)
        val unrequested = CollectionModuleState.initial(AndroidCollectionSource.BATTERY)
        onPersistenceWorker { CollectionLoopStore.of(app).save(listOf(state, required, unrequested)) }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val host = controller.get()
            val count = app.getString(R.string.collection_build_unavailable_count, 2)
            awaitDashboardUi(attempts = 1000) { texts(host.findViewById(R.id.mainFragmentContainer)).any { count in it.text } }
            val notice = app.getString(R.string.required_sources_unavailable)
            assertFalse(texts(host.findViewById(R.id.mainFragmentContainer)).any { notice in it.text })
            val summary = DashboardDataRepository.collectionSummary(app, listOf(state, required, unrequested), stop = null)
            assertEquals(0, summary.disabled)
            assertEquals(0, summary.waitingReview)
            host.selectTab(R.id.nav_data_sharing)
            val label = app.getString(R.string.consent_interaction_events_label)
            val expected = "$label\n" + app.getString(R.string.ds_status_device_unavailable)
            var row: TextView? = null
            awaitDashboardUi(attempts = 1000) {
                row = texts(host.findViewById(R.id.mainFragmentContainer)).firstOrNull { it.text.toString() == expected }
                row != null
            }
            val unavailableLabel = requireNotNull(row)
            assertEquals(1, (unavailableLabel.parent as ViewGroup).childCount)
            assertEquals(1f, unavailableLabel.alpha, 0f)
            assertFalse(texts(host.findViewById(R.id.mainFragmentContainer)).any { notice in it.text })
            val requiredLabel = app.getString(R.string.consent_audio_activity_label)
            val requiredText = texts(host.findViewById(R.id.mainFragmentContainer)).single { it.text.startsWith("$requiredLabel\n") }
            assertEquals("$requiredLabel\n" + app.getString(R.string.ds_status_device_unavailable), requiredText.text.toString())
            assertEquals(1, (requiredText.parent as ViewGroup).childCount)
            val batteryLabel = CollectionConsentCopy.label(app, AndroidCollectionSource.BATTERY)
            assertFalse(texts(host.findViewById(R.id.mainFragmentContainer)).any { it.text.startsWith("$batteryLabel\n") })
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun requiredIdentificationKeepsAnswersAvailableEvenWithLocalPreferenceOff() {
        assertRowStatus(false, true, app.getString(R.string.ds_status_required_collecting), required = true)
    }

    @Test fun requiredIdentificationOnAnUnsharedDeviceKeepsConsentAndHidesOnlyIdentityControls() {
        assertRowStatus(true, true, app.getString(R.string.cap_identify_unshared), required = true, shared = false)
    }

    private fun assertRowStatus(identify: Boolean, notifications: Boolean, status: String, blocked: Boolean = false,
        required: Boolean = false, shared: Boolean = true) {
        AuditStores.install(app, enrolled = true)
        if (required) onPersistenceWorker {
            val store = CollectionLoopStore.of(app)
            store.save(listOf(store.loadAll().getValue(AndroidCollectionSource.USER_IDENTIFICATION).copy(requiredApplied = true)))
        }
        // The channels Chronicle creates before its first prompt (reminder worker or first post).
        Utils.createNotificationChannel(app)
        onPersistenceWorker {
            EncryptedPrefsHelper.getEncryptedPrefs(app).edit()
                .putBoolean(IDENTIFY_USER, identify)
                .putBoolean(SHARED_DEVICE, shared)
                .commit()
        }
        if (!notifications) shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val label = CollectionConsentCopy.label(app, AndroidCollectionSource.USER_IDENTIFICATION)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val host = controller.get()
            awaitDashboardUi(attempts = 1000) { host.supportFragmentManager.findFragmentById(R.id.mainFragmentContainer) != null }
            host.selectTab(R.id.nav_data_sharing)
            host.supportFragmentManager.executePendingTransactions()
            var row: TextView? = null
            awaitDashboardUi(attempts = 1000) {
                row = texts(host.findViewById(R.id.mainFragmentContainer)).firstOrNull { it.text.startsWith("$label\n") }
                row != null
            }
            val rowLabel = requireNotNull(row)
            val toggle = (rowLabel.parent as ViewGroup).getChildAt(1) as MaterialSwitch
            assertTrue(toggle.isChecked)
            val allowed = if (blocked || !shared) app.getString(R.string.ds_status_allowed) + "\n" else ""
            assertEquals("$label\n$allowed$status", rowLabel.text.toString())
            assertEquals(blocked, rowLabel.isClickable)
            if (blocked) {
                assertTrue(rowLabel.performClick())
            } else {
                host.selectTab(R.id.nav_settings)
            }
            val toggleInSettings = host.findViewById<MaterialSwitch>(R.id.identifyUserSwitch)
            if (!shared) {
                val sharing = host.findViewById<MaterialSwitch>(R.id.phoneSharedSwitch)
                awaitDashboardUi(attempts = 1000) { sharing.isShown && sharing.isEnabled }
                assertFalse(sharing.isChecked)
                assertFalse(toggle.isEnabled)
                assertFalse(toggleInSettings.isShown)
                assertFalse(host.findViewById<View>(R.id.deviceUserHeading).isShown)
                assertFalse(host.findViewById<View>(R.id.deviceUserPanel).isShown)
                return
            }
            val settingsStatus = host.findViewById<TextView>(R.id.identifyUserStatus)
            val expectedSettingsStatus = when {
                !identify && !required -> R.string.identify_user_status_off
                !notifications -> R.string.identify_user_status_notification_recovery
                else -> R.string.identify_user_status_active
            }
            awaitDashboardUi(attempts = 1000) { settingsStatus.text.toString() == app.getString(expectedSettingsStatus) }
            assertEquals(!required, toggleInSettings.isEnabled)
            if (required) {
                assertFalse(toggle.isEnabled)
                for (id in listOf(R.id.deviceUserParticipant, R.id.deviceUserSomeoneElse, R.id.deviceUserUnset)) {
                    val answer = host.findViewById<View>(id)
                    assertTrue(answer.isShown && answer.isEnabled)
                }
            }
            if (blocked) assertFalse(toggleInSettings.isChecked) else assertTrue(toggleInSettings.isChecked)
        } finally { controller.pause().stop().destroy() }
    }

    private fun texts(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }
}
