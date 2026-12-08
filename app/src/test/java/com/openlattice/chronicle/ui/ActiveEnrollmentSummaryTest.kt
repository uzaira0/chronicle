package com.openlattice.chronicle.ui

import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.PlatformPolicyActivity
import com.openlattice.chronicle.R
import com.openlattice.chronicle.ServerEnrollmentActivity
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.capability.CollectionCapabilityResolver
import com.openlattice.chronicle.collection.capability.DistributionChannel
import com.openlattice.chronicle.collection.capability.DistributionModulePolicy
import com.openlattice.chronicle.collection.capability.activeModulePermissionStatus
import com.openlattice.chronicle.collection.state.CollectionModuleState
import com.openlattice.chronicle.collection.state.ParticipantDecision
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.services.withdrawal.WithdrawalState
import com.openlattice.chronicle.storage.ChronicleDb
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowPowerManager
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], qualifiers = "en")
class ActiveEnrollmentSummaryTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    @After fun resetBrowserAndToasts() {
        shadowOf(context as Application).checkActivities(false)
        ShadowToast.reset()
    }

    @Test
    fun activeEnrollmentSummaryIdentifiesOneStudyParticipantAndServer() {
        val server = UploadServerSummary(
            id = 17L,
            name = "Example University Sleep Study",
            url = "https://research.example.org/chronicle",
            enabled = true,
            healthLabel = "Healthy",
            lastSuccess = null,
            history = emptyList(),
            responsibleInstitution = "Example University",
            researchContact = "sleep-study@example.org",
            privacyPolicyUrl = "https://research.example.org/privacy",
            disclosureVersion = "consent-3",
        )

        assertEquals(
            "Active study enrollment\n" +
                "Study ID: 11111111-1111-1111-1111-111111111111\n" +
                "Participant reference: participant-456\n" +
                "Study server: Example University Sleep Study\n" +
                "Server host: research.example.org\n" +
                "Server origin: https://research.example.org/chronicle\n" +
                "Responsible institution: Example University\n" +
                "Research contact: sleep-study@example.org\n" +
                "Disclosure version: consent-3\n" +
                "Uploads: active\n" +
                "Connection: Healthy",
            activeEnrollmentSummary(UUID.fromString("11111111-1111-1111-1111-111111111111"),
                "participant-456", server, context.copyResolver()),
        )
    }

    @Test
    fun missingEnrollmentHasAnExplicitSingularSummary() {
        assertEquals(
            "No active study enrollment is configured on this device.",
            activeEnrollmentSummary(null, "", null, context.copyResolver()),
        )
    }

    /** The device-user choice is its own panel, shown only while the participant's Identify device user switch is on. */
    @Test
    fun userIdentificationControlsRequireActiveManifestScopeAndLocalChoice() {
        // (active enrollment, study authorized, participant switch on) -> (switch shown, switch enabled, choice shown)
        val expected = mapOf(
            Triple(false, false, false) to UserIdentificationControlState(false, false, false),
            Triple(false, false, true) to UserIdentificationControlState(false, false, false),
            Triple(false, true, false) to UserIdentificationControlState(false, false, false),
            Triple(false, true, true) to UserIdentificationControlState(false, false, false),
            Triple(true, false, false) to UserIdentificationControlState(false, false, false),
            Triple(true, false, true) to UserIdentificationControlState(false, false, false),
            Triple(true, true, false) to UserIdentificationControlState(visible = true, switchEnabled = true, deviceUserChoiceVisible = false),
            Triple(true, true, true) to UserIdentificationControlState(visible = true, switchEnabled = true, deviceUserChoiceVisible = true),
        )
        expected.forEach { (inputs, state) ->
            assertEquals(inputs.toString(), state, userIdentificationControlState(inputs.first, inputs.second, inputs.third))
        }
    }

    /** The state is on the button: a check, the success colour and a spoken "allowed"; it still opens the same screen. */
    @Test
    fun anAccessButtonShowsAllowedOnItselfAndStaysUsable() {
        val controller = Robolectric.buildActivity(AppCompatActivity::class.java)
        controller.get().setTheme(R.style.AppTheme)
        controller.setup()
        try {
            controller.get().setContentView(R.layout.fragment_settings_home)
            val button = controller.get().findViewById<MaterialButton>(R.id.batterySettingsButton)
            var taps = 0
            button.setOnClickListener { taps++ }
            val fill = context.getColor(R.color.eq_success)
            for (allowed in listOf(true, false, true)) {
                button.showAccessAllowed(allowed)
                assertEquals(allowed, button.icon != null)
                assertEquals(allowed, button.isActivated)
                assertEquals(allowed, button.backgroundTintList?.getColorForState(button.drawableState, 0) == fill)
                assertEquals(if (allowed) context.getString(R.string.settings_access_allowed_cd, button.text) else null,
                    button.contentDescription?.toString())
                assertTrue(button.isEnabled)
                assertTrue(button.performClick())
            }
            assertEquals(3, taps)
        } finally { controller.pause().stop().destroy() }
    }

    @Test
    fun aDeviceUserChoiceCannotDisappearWhenItsSelectedButtonIsTappedAgain() {
        val fragment = Fragment(R.layout.fragment_settings_home)
        withHostedFragment(fragment) {
            val group = fragment.requireView().findViewById<MaterialButtonToggleGroup>(R.id.deviceUserGroup)
            val button = group.findViewById<MaterialButton>(R.id.deviceUserParticipant)
            group.check(button.id)
            button.performClick()
            assertEquals(button.id, group.checkedButtonId)
            assertEquals(context.getColor(R.color.eq_primary),
                button.backgroundTintList?.getColorForState(button.drawableState, 0))
        }
    }

    @Test @Config(sdk = [34])
    fun openingNotificationSettingsKeepsTheSwitchAtTheActualGrantUntilSettingsChangesIt() {
        assumeTrue(DistributionModulePolicy.supports(AndroidCollectionSource.NOTIFICATION_ACTIVITY))
        AuditStores.install(context, enrolled = true)
        shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationListenerAccessGranted(
            ComponentName(context.packageName, "com.openlattice.chronicle.services.notifications.NotificationListener"), true)
        val fragment = SettingsHomeFragment()
        withHostedFragment(fragment) {
            val toggle = fragment.requireView().findViewById<MaterialSwitch>(R.id.notificationAccessSwitch)
            awaitDashboardUi { toggle.visibility == View.VISIBLE && toggle.isChecked }
            toggle.performClick()
            assertTrue("only Android Settings can revoke the grant", toggle.isChecked)
        }
    }

    @Test @Config(sdk = [34], shadows = [HeldBatteryExemption::class])
    fun settingsControlsRecoverAfterOneSlowReadWithoutLeavingTheScreen() {
        AuditStores.install(context, enrolled = true)
        val fragment = SettingsHomeFragment()
        HeldBatteryExemption.holdNextRead()
        try {
            withHostedFragment(fragment) {
                val view = fragment.requireView()
                val button = view.findViewById<MaterialButton>(R.id.batterySettingsButton)
                val status = view.findViewById<TextView>(R.id.identifyUserStatus)
                awaitDashboardUi { HeldBatteryExemption.entered.count == 0L }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(DASHBOARD_READ_TIMEOUT_MS))
                assertEquals(context.getString(R.string.dashboard_settings_unavailable), status.text.toString())
                assertEquals(View.GONE, button.visibility)

                shadowOf(context.getSystemService(PowerManager::class.java))
                    .setIgnoringBatteryOptimizations(context.packageName, true)
                HeldBatteryExemption.proceed.countDown()
                awaitDashboardUi {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
                    button.visibility == View.VISIBLE && button.isEnabled && button.isActivated
                }
            }
        } finally { HeldBatteryExemption.proceed.countDown() }
    }

    @Test @Config(sdk = [34], shadows = [HeldBatteryExemption::class])
    fun anOlderRefreshCannotOverwriteTheGrantReadAfterReturningFromSettings() {
        AuditStores.install(context, enrolled = true)
        val fragment = SettingsHomeFragment()
        withHostedFragment(fragment) { controller ->
            val button = fragment.requireView().findViewById<MaterialButton>(R.id.batterySettingsButton)
            awaitDashboardUi { button.visibility == View.VISIBLE }
            assertFalse(button.isActivated)
            HeldBatteryExemption.holdNextRead()
            try {
                controller.pause().resume()
                awaitDashboardUi(attempts = 1000) { HeldBatteryExemption.entered.count == 0L }
                val older = fragment.viewLifecycleOwner.lifecycleScope.coroutineContext[Job]!!.children.single()
                shadowOf(context.getSystemService(PowerManager::class.java))
                    .setIgnoringBatteryOptimizations(context.packageName, true)
                controller.pause().resume()
                awaitDashboardUi { button.isActivated }
                HeldBatteryExemption.proceed.countDown()
                awaitDashboardUi { older.isCompleted }
                assertTrue("the latest resume owns the displayed grant", button.isActivated)
            } finally { HeldBatteryExemption.proceed.countDown() }
        }
    }

    @Implements(PowerManager::class)
    class HeldBatteryExemption : ShadowPowerManager() {
        @Implementation
        override fun isIgnoringBatteryOptimizations(packageName: String): Boolean {
            val granted = super.isIgnoringBatteryOptimizations(packageName)
            if (reads.incrementAndGet() == heldRead) {
                entered.countDown()
                check(proceed.await(10, TimeUnit.SECONDS))
            }
            return granted
        }

        companion object {
            private val reads = AtomicInteger()
            private var heldRead = -1
            var entered = CountDownLatch(1)
            var proceed = CountDownLatch(1)

            fun holdNextRead() {
                entered = CountDownLatch(1)
                proceed = CountDownLatch(1)
                heldRead = reads.get() + 1
            }
        }
    }

    @Test
    fun settingsShowTheEnrollmentSummaryAndDistributionAppropriateServerControls() {
        AuditStores.install(context, enrolled = true)
        val server = requireNotNull(ChronicleDb.getInstance(context).uploadServerDao().getConfiguredServer())
        val fragment = SettingsHomeFragment()
        withHostedFragment(fragment) { controller ->
            val view = fragment.requireView()
            val summary = view.findViewById<TextView>(R.id.settingsServerSummary)
            awaitDashboardUi { summary.text.contains(server.name) }
            assertEquals(View.VISIBLE, summary.visibility)
            val manualVisibility = when (DistributionChannel.current()) {
                DistributionChannel.AMAZON -> View.GONE
                else -> View.VISIBLE
            }
            assertEquals(manualVisibility, view.findViewById<View>(R.id.settingsServerList).visibility)
            // Every flavor reaches Withdraw from study through the study server details.
            assertEquals(View.VISIBLE, view.findViewById<View>(R.id.openServerSettingsButton).visibility)
            assertFalse(summary.text.contains("fixed to BCM"))
            assertTrue(view.findViewById<View>(R.id.studyPrivacyPolicyButton).hasOnClickListeners())
            view.findViewById<View>(R.id.privacyPolicyButton).performClick()
            assertEquals(PlatformPolicyActivity::class.java.name,
                shadowOf(controller.get()).nextStartedActivity.component?.className)
        }
    }

    /** The participant who wants to leave the study reaches this study's server screen from Settings. */
    @Test
    fun theStudyServerControlsOpenThisEnrollmentsServerScreen() {
        AuditStores.install(context, enrolled = true)
        val server = requireNotNull(ChronicleDb.getInstance(context).uploadServerDao().getConfiguredServer())
        val fragment = SettingsHomeFragment()
        withHostedFragment(fragment) { controller ->
            val view = fragment.requireView()
            awaitDashboardUi { view.findViewById<TextView>(R.id.settingsServerSummary).text.contains(server.name) }
            fun opened(): Intent? = shadowOf(controller.get()).nextStartedActivity
            view.findViewById<View>(R.id.openServerSettingsButton).performClick()
            awaitDashboardUi { shadowOf(controller.get()).peekNextStartedActivity() != null }
            val details = checkNotNull(opened())
            assertEquals(ServerEnrollmentActivity::class.java.name, details.component?.className)
            assertEquals(server.id, details.getLongExtra(ServerEnrollmentActivity.EXTRA_SERVER_ID, -1))
            val list = view.findViewById<android.view.ViewGroup>(R.id.settingsServerList)
            if (list.visibility == View.VISIBLE) {
                awaitDashboardUi { list.childCount == 1 }
                ((list.getChildAt(0) as android.view.ViewGroup).getChildAt(0)).performClick()
                val row = checkNotNull(opened())
                assertEquals(ServerEnrollmentActivity::class.java.name, row.component?.className)
                assertEquals(server.id, row.getLongExtra(ServerEnrollmentActivity.EXTRA_SERVER_ID, -1))
            }
        }
    }

    /**
     * H-POLICY-LINK: on Android 11+ a browser the app cannot see still opens the study's privacy and withdrawal pages
     * (no resolveActivity gate), and a phone with no browser at all says so instead of doing nothing.
     */
    @Test
    @Config(sdk = [34])
    fun studyPolicyLinksOpenTheBrowserOrSayThereIsNone() {
        AuditStores.install(context, enrolled = true)
        val server = requireNotNull(ChronicleDb.getInstance(context).uploadServerDao().getConfiguredServer())
        val fragment = SettingsHomeFragment()
        withHostedFragment(fragment) { controller ->
            val view = fragment.requireView()
            awaitDashboardUi { view.findViewById<TextView>(R.id.settingsServerSummary).text.contains(server.name) }
            val links = mapOf(R.id.studyPrivacyPolicyButton to "https://research.example.org/privacy",
                R.id.studyWithdrawalSettingsButton to "https://research.example.org/withdraw")
            awaitDashboardUi { links.keys.all { view.findViewById<View>(it).visibility == View.VISIBLE } }
            for ((button, url) in links) {
                generateSequence { shadowOf(controller.get()).nextStartedActivity }.toList()
                assertTrue(view.findViewById<View>(button).performClick())
                val opened = shadowOf(controller.get()).nextStartedActivity
                assertEquals(Intent.ACTION_VIEW, opened?.action)
                assertEquals(Uri.parse(url), opened?.data)
            }
            shadowOf(context as Application).checkActivities(true)
            for (button in links.keys) {
                ShadowToast.reset()
                assertTrue(view.findViewById<View>(button).performClick())
                assertEquals(context.getString(R.string.no_browser_for_link), ShadowToast.getTextOfLatestToast())
                assertFalse(controller.get().isFinishing)
            }
        }
    }

    @Test
    @Config(sdk = [34])
    fun surveyNotificationRecoveryIsIndependentOfIdentificationConsent() {
        AuditStores.install(context, enrolled = true)
        val db = ChronicleDb.getInstance(context)
        onPersistenceWorker {
            val dao = db.collectionModuleStateDao()
            dao.upsert(dao.get(AndroidCollectionSource.USER_IDENTIFICATION.id)!!.copy(decision = ParticipantDecision.DECLINED.name))
            EnrollmentSettings(context).setAwarenessNotificationsEnabled(true)
        }
        shadowOf(context as Application).denyPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val fragment = SettingsHomeFragment()
        withHostedFragment(fragment) {
            val view = fragment.requireView()
            awaitDashboardUi { view.findViewById<View>(R.id.batterySettingsButton).visibility == View.VISIBLE }
            val button = view.findViewById<View>(R.id.surveyNotificationSettingsButton)
            val status = view.findViewById<TextView>(R.id.surveyNotificationStatus)
            val visibility = if (BuildConfig.ALLOW_PARTICIPANT_FORM_REMINDERS) View.VISIBLE else View.GONE
            assertEquals(visibility, button.visibility)
            assertEquals(visibility, status.visibility)
            if (BuildConfig.ALLOW_PARTICIPANT_FORM_REMINDERS) {
                assertTrue(status.text.contains("blocked"))
                assertTrue(button.hasOnClickListeners())
            }
        }
    }

    @Test
    fun suppressedBatteryGuidanceStillHasAStatusAndRecoveryControl() {
        AuditStores.install(context, enrolled = true)
        EnrollmentSettings(context).toggleBatteryOptimizationDialog(false)
        val fragment = SettingsHomeFragment()
        withHostedFragment(fragment) { controller ->
            val button = fragment.requireView().findViewById<View>(R.id.batterySettingsButton)
            awaitDashboardUi { button.visibility == View.VISIBLE }
            assertFalse("exemption missing: not shown as allowed", button.isActivated)
            assertTrue(button.performClick())
            // Granted in Settings: the next resume shows it on the button, which still opens the same screen.
            shadowOf(context.getSystemService(PowerManager::class.java))
                .setIgnoringBatteryOptimizations(context.packageName, true)
            controller.pause().resume()
            awaitDashboardUi { button.isActivated }
            assertTrue(button.performClick())
        }
    }

    @Test fun batteryExemptionDoesNotVerifyXiaomiAutostart() {
        org.robolectric.shadows.ShadowBuild.setManufacturer("xiaomi")
        AuditStores.install(context, enrolled = true)
        shadowOf(context.getSystemService(PowerManager::class.java))
            .setIgnoringBatteryOptimizations(context.packageName, true)
        val fragment = SettingsHomeFragment()
        withHostedFragment(fragment) {
            val oem = fragment.requireView().findViewById<MaterialButton>(R.id.oemSettingsButton)
            val battery = fragment.requireView().findViewById<MaterialButton>(R.id.batterySettingsButton)
            awaitDashboardUi { battery.isActivated && oem.visibility == View.VISIBLE }
            assertFalse("Xiaomi autostart is unobservable", oem.isActivated)
            assertTrue(oem.text.toString().contains("check in settings", ignoreCase = true))
            assertEquals(null, oem.icon)
            assertTrue(oem.isEnabled)
        }
    }

    @Test
    fun suppressedOemGuidanceStillHasARecoveryControl() {
        org.robolectric.shadows.ShadowBuild.setManufacturer("samsung")
        AuditStores.install(context, enrolled = true)
        EnrollmentSettings(context).toggleOemGuidanceDialog(false)
        val fragment = SettingsHomeFragment()
        withHostedFragment(fragment) {
            val button = fragment.requireView().findViewById<View>(R.id.oemSettingsButton)
            awaitDashboardUi { button.visibility == View.VISIBLE }
            assertTrue(button.performClick())
        }
    }

    @Test
    fun unsupportedSavedModulesDoNotRequestAccessInAnApprovedRegistryDistribution() {
        val states = AndroidCollectionSource.entries.map {
            notificationState(it, serverEnabled = true, decision = ParticipantDecision.ACCEPTED)
        }
        val environment = CollectionCapabilityResolver.snapshot(context).copy(
            distribution = DistributionChannel.AMAZON,
            restrictedCollectorsCompiledIn = true,
            googleServicesAvailable = true,
            healthConnectAvailable = true,
            healthConnectGranted = false,
            usageAccessGranted = false,
            grantedRuntimePermissions = emptySet(),
            notificationListenerEnabled = false,
            accessibilityEnabled = false,
        )
        val status = activeModulePermissionStatus(states, environment)
        assertTrue(status.needUsageAccess)
        assertTrue(status.missingRuntime.isEmpty())
        assertFalse(status.needNotificationListener)
        assertFalse(status.needAccessibility)
        assertFalse(status.needHealthConnect)
    }

    @Test
    fun notificationListenerAccessRequiresAnActiveAcceptedModuleAndNoWithdrawal() {
        val accepted = notificationState(
            serverEnabled = true,
            decision = ParticipantDecision.ACCEPTED,
        )
        assertEquals(
            DistributionModulePolicy.supports(accepted.moduleId),
            notificationAccessMayBeRequested(
                activeEnrollment = true,
                withdrawalState = WithdrawalState.NONE,
                moduleStates = listOf(accepted),
            ),
        )

        listOf(
            notificationState(serverEnabled = false, decision = ParticipantDecision.ACCEPTED),
            notificationState(serverEnabled = true, decision = ParticipantDecision.UNDECIDED),
            notificationState(serverEnabled = true, decision = ParticipantDecision.DECLINED),
        ).forEach { inactive ->
            assertFalse(
                notificationAccessMayBeRequested(
                    activeEnrollment = true,
                    withdrawalState = WithdrawalState.NONE,
                    moduleStates = listOf(inactive),
                ),
            )
        }
        assertFalse(
            notificationAccessMayBeRequested(
                activeEnrollment = false,
                withdrawalState = WithdrawalState.NONE,
                moduleStates = listOf(accepted),
            ),
        )
        WithdrawalState.entries.filterNot { it == WithdrawalState.NONE }.forEach { withdrawal ->
            assertFalse(
                notificationAccessMayBeRequested(
                    activeEnrollment = true,
                    withdrawalState = withdrawal,
                    moduleStates = listOf(accepted),
                ),
            )
        }
        assertFalse(
            notificationAccessMayBeRequested(
                activeEnrollment = true,
                withdrawalState = WithdrawalState.NONE,
                moduleStates = listOf(
                    accepted,
                    notificationState(
                        moduleId = AndroidCollectionSource.BATTERY,
                        serverEnabled = true,
                        decision = ParticipantDecision.DECLINED,
                    ).copy(requiredApplied = true),
                ),
            ),
        )

    }

    @Test
    fun audioOnlyStudyCanRequestNotificationListenerAccess() {
        val audioOnly = notificationState(
            moduleId = AndroidCollectionSource.AUDIO_CONTENT,
            serverEnabled = true,
            decision = ParticipantDecision.ACCEPTED,
        )
        assertEquals(
            DistributionModulePolicy.supports(audioOnly.moduleId),
            notificationAccessMayBeRequested(
                activeEnrollment = true,
                withdrawalState = WithdrawalState.NONE,
                moduleStates = listOf(audioOnly),
            ),
        )
        assertEquals(
            if (DistributionModulePolicy.supports(audioOnly.moduleId)) setOf(audioOnly.moduleId) else emptySet(),
            activeNotificationAccessModules(listOf(audioOnly)),
        )
    }

    private fun notificationState(
        moduleId: AndroidCollectionSource = AndroidCollectionSource.NOTIFICATION_ACTIVITY,
        serverEnabled: Boolean,
        decision: ParticipantDecision,
    ): CollectionModuleState = CollectionModuleState(
        moduleId = moduleId,
        serverEnabled = serverEnabled,
        decision = decision,
        decidedAtEpochMillis = if (decision == ParticipantDecision.UNDECIDED) null else 1L,
        requiredApplied = false,
        appliedVersion = 1,
    )

}
