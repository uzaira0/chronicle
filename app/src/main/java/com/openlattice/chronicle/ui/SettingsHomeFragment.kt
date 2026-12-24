package com.openlattice.chronicle.ui

import com.openlattice.chronicle.preferences.IDENTIFY_USER
import com.openlattice.chronicle.preferences.AppliedOperationalModules
import com.openlattice.chronicle.preferences.configuredStudyModuleEnabled
import com.openlattice.chronicle.EnrolledWork
import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.children
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import android.widget.RadioGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.openlattice.chronicle.BatteryOptimizationExemptionDialog
import com.openlattice.chronicle.OemBackgroundGuidance
import com.openlattice.chronicle.OemBackgroundGuidanceDialog
import com.openlattice.chronicle.hasIgnoreBatteryOptimization
import com.openlattice.chronicle.services.notifications.CHANNEL_ID
import com.openlattice.chronicle.services.notifications.deviceMonitoringMayRun
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.LicensesActivity
import com.openlattice.chronicle.PlatformPolicyActivity
import com.openlattice.chronicle.R
import com.openlattice.chronicle.ServerEnrollmentActivity
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.capability.DistributionChannel
import com.openlattice.chronicle.collection.capability.activePermissionModules
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.identification.DeviceUser
import com.openlattice.chronicle.collection.identification.TargetUserRouter
import com.openlattice.chronicle.collection.permissions.ModulePermissions
import com.openlattice.chronicle.collection.permissions.PermissionKind
import com.openlattice.chronicle.collection.state.CollectionGate
import com.openlattice.chronicle.collection.state.CollectionLoopStore
import com.openlattice.chronicle.collection.state.CollectionModuleState
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.StorageAdmission
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.preferences.EncryptedPrefsHelper
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.services.notifications.DeviceUnlockMonitoringService
import com.openlattice.chronicle.services.upload.DeviceSharingReporter
import com.openlattice.chronicle.services.notifications.IDENTIFY_USER_CHANNEL_ID
import com.openlattice.chronicle.services.notifications.UnlockMonitoringRuntimeStatus
import com.openlattice.chronicle.services.notifications.hasNotificationListenerAccess
import com.openlattice.chronicle.services.notifications.hasNotificationPermission
import com.openlattice.chronicle.services.notifications.hasPostNotificationsRuntimePermission
import com.openlattice.chronicle.services.notifications.notificationPopsUp
import com.openlattice.chronicle.services.notifications.notificationSettingsIntent
import com.openlattice.chronicle.services.withdrawal.WithdrawalState
import com.openlattice.chronicle.services.withdrawal.WithdrawalStateStore
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LocalStoreRecoveryRequiredException
import com.openlattice.chronicle.utils.DeviceSettingsNavigator
import com.openlattice.chronicle.utils.ExternalLinks
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "SettingsHomeFragment"

internal fun notificationAccessControlShown(buildAllows: Boolean, active: Boolean,
                                            modules: Collection<CollectionModuleState>): Boolean =
    buildAllows && active && modules.any {
        it.serverEnabled && !it.unavailable && ModulePermissions.needsKind(listOf(it.moduleId), PermissionKind.NOTIFICATION_LISTENER)
    }

class SettingsHomeFragment : Fragment(R.layout.fragment_settings_home) {
    private var refreshJob: Job? = null
    private var sharingSave: Job? = null
    private var activeStudyPrivacyUrl: String? = null
    private var activeStudyWithdrawalUrl: String? = null
    private var refreshingControls: Boolean = false
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> if (granted) (activity as? com.openlattice.chronicle.MainActivity)?.onNotificationsAllowed()
        val toggle = view?.findViewById<MaterialSwitch>(R.id.identifyUserSwitch) ?: return@registerForActivityResult
        toggle.isChecked = false
        if (granted) {
            showIdentifyUserDisclosure(toggle)
        } else {
            showNotificationPermissionRecovery()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        view.bindSettingsRows()
        bindControls(view)
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)
        // Restoring a checked radio button fires a change callback. A restored view must never
        // end the current Shared Device Use span or record a second answer.
        requireView().findViewById<RadioGroup>(R.id.deviceUserGroup)
            .setOnCheckedChangeListener { _, checkedId ->
                if (refreshingControls) return@setOnCheckedChangeListener
                val user = when (checkedId) {
                    R.id.deviceUserParticipant -> DeviceUser.STUDY_PARTICIPANT
                    R.id.deviceUserSomeoneElse -> DeviceUser.SOMEONE_ELSE
                    R.id.deviceUserUnset -> DeviceUser.NOT_SET
                    else -> return@setOnCheckedChangeListener
                }
                persistTargetUser(user)
            }
    }

    override fun onResume() {
        super.onResume()
        view?.let { refresh(it) }
    }

    override fun onPause() {
        refreshJob?.cancel()
        super.onPause()
    }

    private fun bindControls(view: View) {
        view.findViewById<ActionRow>(R.id.surveyNotificationSettingsButton).setOnClickListener {
            DeviceSettingsNavigator.open(requireContext(), notificationSettingsIntent(requireContext(), CHANNEL_ID))
        }
        view.findViewById<ActionRow>(R.id.batterySettingsButton).setOnClickListener {
            BatteryOptimizationExemptionDialog().show(parentFragmentManager, "batteryExemption")
        }
        view.findViewById<ActionRow>(R.id.oemSettingsButton).setOnClickListener {
            OemBackgroundGuidanceDialog().show(parentFragmentManager, "oemBackgroundGuidance")
        }
        bindIdentificationControls(view)

        if (BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS) {
            view.findViewById<MaterialSwitch>(R.id.notificationAccessSwitch)
                .setOnClickListener { toggle ->
                    if (refreshingControls) return@setOnClickListener
                    val granted = hasNotificationListenerAccess(requireContext())
                    (toggle as MaterialSwitch).isChecked = granted
                    // Turning granted access off needs no module and no disclosure: Android's own screen does it.
                    if (granted) openNotificationListenerSettings()
                    else confirmNotificationAccess()
                }
        }

        view.findViewById<ActionRow>(R.id.openSourceLicensesButton).setOnClickListener {
            startActivity(Intent(requireContext(), LicensesActivity::class.java))
        }
        view.findViewById<ActionRow>(R.id.privacyPolicyButton).setOnClickListener {
            startActivity(Intent(requireContext(), PlatformPolicyActivity::class.java))
        }
        view.findViewById<ActionRow>(R.id.studyWithdrawalSettingsButton).setOnClickListener {
            activeStudyWithdrawalUrl?.let { url -> ExternalLinks.openHttps(requireContext(), url) }
        }
        view.findViewById<ActionRow>(R.id.reminderTimingButton).apply {
            setOnClickListener { showReminderTimingOptions() }
        }
        view.findViewById<ActionRow>(R.id.studyPrivacyPolicyButton).setOnClickListener {
            activeStudyPrivacyUrl?.let { url -> ExternalLinks.openHttps(requireContext(), url) }
        }
    }

    private fun bindIdentificationControls(view: View) {
        view.findViewById<MaterialSwitch>(R.id.identifyUserSwitch).setOnClickListener { clicked ->
            if (refreshingControls) return@setOnClickListener
            val toggle = clicked as MaterialSwitch
            if (!toggle.isChecked) {
                setIdentifyUserEnabled(false)
                return@setOnClickListener
            }
            toggle.isChecked = false
            when (
                identifyUserNotificationAction(
                    sdkInt = Build.VERSION.SDK_INT,
                    runtimePermissionGranted = hasPostNotificationsRuntimePermission(requireContext()),
                    notificationsEnabled = hasNotificationPermission(requireContext(), IDENTIFY_USER_CHANNEL_ID),
                )
            ) {
                IdentifyUserNotificationAction.PROCEED -> showIdentifyUserDisclosure(toggle)
                IdentifyUserNotificationAction.REQUEST_RUNTIME ->
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                IdentifyUserNotificationAction.OPEN_SETTINGS -> showNotificationPermissionRecovery()
            }
        }

        view.findViewById<ActionRow>(R.id.identifyUserNotificationSettingsButton).setOnClickListener {
            openIdentifyUserNotificationSettings()
        }
    }

    private fun showReminderTimingOptions() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.reminder_timing_title)
            .setMessage(R.string.reminder_timing_optional)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.reminder_timing_review) { _, _ ->
                DeviceSettingsNavigator.open(requireContext(), Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
                    .setData(Uri.parse("package:${requireContext().packageName}")))
            }.show()
    }

    private data class IdentificationUpdateResult(val failureMessage: Int?, val targetResult: ModuleResult?)

    private fun setIdentifyUserEnabled(enabled: Boolean) {
        val context = requireContext()
        val appContext = context.applicationContext
        if (enabled && !hasNotificationPermission(appContext, IDENTIFY_USER_CHANNEL_ID)) {
            view?.findViewById<MaterialSwitch>(R.id.identifyUserSwitch)?.isChecked = false
            showNotificationPermissionRecovery()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch(storageFailureHandler()) {
            val (failureMessage, targetResult) = withContext(Dispatchers.IO) {
                val settings = EnrollmentSettings(appContext)
                var targetResult: ModuleResult? = null
                var studyAuthorized = false
                val persisted = ResearchPersistenceGate.persistIfActive(appContext) {
                    // Re-check the authenticated manifest after the disclosure dialog and under
                    // the same withdrawal barrier as the preference/write transition.
                    studyAuthorized = settings.isUserIdentificationStudyAuthorized() &&
                        CollectionGate.collects(appContext, AndroidCollectionSource.USER_IDENTIFICATION)
                    if (!studyAuthorized) return@persistIfActive
                    // A study revision may have arrived while Settings was open.
                    if (!enabled) {
                        val current = CollectionLoopStore.of(appContext).loadAll()
                        if (current[AndroidCollectionSource.USER_IDENTIFICATION]?.requiredApplied == true) return@persistIfActive
                    }
                    check(
                        EncryptedPrefsHelper.getEncryptedPrefs(appContext)
                            .edit()
                            .putBoolean(IDENTIFY_USER, enabled)
                            .commit(),
                    ) { "Failed to persist identify-user preference" }
                    if (enabled) {
                        DeviceUnlockMonitoringService.startAuthorizedService(appContext)
                    } else {
                        targetResult = TargetUserRouter.setTargetUser(
                            appContext,
                            DeviceUser.NOT_SET,
                            settings,
                        )
                        DeviceUnlockMonitoringService.reconcile(appContext)
                    }
                    // The survey reminder is armed only on a shared phone.
                    EnrolledWork.rescheduleNotifications(appContext)
                }
                val failureMessage = if (persisted && studyAuthorized) null else identificationFailureMessage(appContext, settings)
                IdentificationUpdateResult(failureMessage, targetResult)
            }
            reportIdentificationResult(appContext, failureMessage, targetResult)
            view?.let(::refresh)
        }
    }

    /** Names why an identify-user change was not saved, checked in the order a participant can act on it. */

    private fun reportIdentificationResult(appContext: Context, failureMessage: Int?, targetResult: ModuleResult?) {
        val message = when {
            failureMessage != null -> failureMessage
            targetResult is ModuleResult.Skipped -> TargetUserRouter.failureMessage(targetResult)
            targetResult != null && targetResult !is ModuleResult.Ok -> R.string.settings_identification_off_save_failed
            else -> null
        }
        if (message != null) {
            Toast.makeText(requireContext(), getString(message), Toast.LENGTH_LONG).show()
        } else if (targetResult is ModuleResult.Ok) {
            EnrolledWork.rescheduleSync(appContext)
        }
    }

    private fun showIdentifyUserDisclosure(toggle: MaterialSwitch) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.identify_user_disclosure_title)
            .setMessage(R.string.identify_user_disclosure_body)
            .setNegativeButton(android.R.string.cancel) { _, _ -> toggle.isChecked = false }
            .setPositiveButton(R.string.continue_action) { _, _ -> setIdentifyUserEnabled(true) }
            .show()
    }

    private fun showNotificationPermissionRecovery() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.settings_notifications_title)
            .setMessage(R.string.settings_notifications_body)
            .setNegativeButton(android.R.string.cancel) { _, _ -> view?.let(::refresh) }
            .setPositiveButton(R.string.settings_open_notification_settings) { _, _ ->
                openIdentifyUserNotificationSettings()
            }
            .show()
    }

    private fun openIdentifyUserNotificationSettings() {
        DeviceSettingsNavigator.open(
            requireContext(),
            notificationSettingsIntent(requireContext(), IDENTIFY_USER_CHANNEL_ID),
        )
    }

    private fun persistTargetUser(user: DeviceUser) {
        val appContext = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch(storageFailureHandler()) {
            val result = try {
                withContext(Dispatchers.IO) {
                    TargetUserRouter.setTargetUser(appContext, user)
                }
            } catch (error: LocalStoreRecoveryRequiredException) {
                requireActivity().openStoreRecovery(error)
                return@launch
            }
            if (result is ModuleResult.Ok) {
                EnrolledWork.rescheduleSync(appContext)
            } else {
                Log.w(TAG, "Target-user update failed: ${result.label}")
                // Restore the last committed choice so tapping the failed option fires a new change.
                view?.let(::refresh)
                Toast.makeText(
                    requireContext(),
                    getString(TargetUserRouter.failureMessage(result)),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun refresh(view: View) {
        refreshJob?.cancel()
        val appContext = requireContext().applicationContext
        view.findViewById<View>(R.id.reminderTimingButton).visibility = View.GONE
        view.findViewById<View>(R.id.surveyNotificationSettingsButton).visibility = View.GONE
        view.findViewById<View>(R.id.settingsUnavailable).visibility = View.GONE
        // Lock participant controls until the Room-backed active-enrollment proof is read off-main.
        view.findViewById<View>(R.id.deviceUserHeading).visibility = View.GONE
        view.findViewById<View>(R.id.settingsIdentificationPanel).visibility = View.GONE
        view.findViewById<View>(R.id.androidSettingsHeading).visibility = View.GONE
        view.findViewById<View>(R.id.notificationAccessSwitchRow).visibility = View.GONE
        view.findViewById<View>(R.id.phoneSharedSwitchRow).visibility = View.GONE
        view.findViewById<MaterialSwitch>(R.id.phoneSharedSwitch).visibility = View.GONE
        view.findViewById<MaterialSwitch>(R.id.identifyUserSwitch).apply {
            visibility = View.GONE
            isEnabled = false
        }
        view.findViewById<TextView>(R.id.identifyUserStatus).visibility = View.GONE
        view.findViewById<ActionRow>(R.id.identifyUserNotificationSettingsButton).visibility = View.GONE
        view.findViewById<View>(R.id.deviceUserPanel).visibility = View.GONE
        view.findViewById<MaterialSwitch>(R.id.notificationAccessSwitch).visibility = View.GONE
        refreshJob = viewLifecycleOwner.lifecycleScope.launch(storageFailureHandler()) {
            launch {
                readSettingsCard({
                    DashboardDataRepository.enrollment(appContext) to
                        DashboardDataRepository.servers(appContext, includeHistory = false)
                }) { study ->
                    renderStudy(view, study?.first, study?.second.orEmpty())
                }
            }
            sharingSave?.join()
            readSettingsCard({
                readSettingsState(appContext)
            }) { state ->
                if (state != null) {
                    renderRefresh(view, state)
                } else {
                    view.findViewById<View>(R.id.settingsUnavailable).visibility = View.VISIBLE
                }
            }
        }
    }

    private fun readSettingsState(appContext: Context): SettingsRefreshState {
        val settings = EnrollmentSettings(appContext)
        val activeEnrollment = ResearchPersistenceGate.isActiveEnrollment(appContext)
        val userIdentificationAuthorized =
            activeEnrollment &&
                settings.isUserIdentificationStudyAuthorized() &&
                CollectionGate.collects(appContext, AndroidCollectionSource.USER_IDENTIFICATION)
        val userIdentificationPreferenceEnabled =
            userIdentificationAuthorized && settings.isUserIdentificationEnabled()
        return SettingsRefreshState(
            withdrawal = WithdrawalStateStore(appContext).state(),
            access = SettingsAccessState(
                surveyReminderEnabled = activeEnrollment && studyRemindersEnabled(appContext),
                surveyNotificationGranted = hasNotificationPermission(appContext, CHANNEL_ID),
                batteryExempt = hasIgnoreBatteryOptimization(appContext),
                monitoringAuthorized = deviceMonitoringMayRun(appContext),
            ),
            activeEnrollment = activeEnrollment,
            userIdentificationAuthorized = userIdentificationAuthorized,
            userIdentificationPreferenceEnabled = userIdentificationPreferenceEnabled,
            notificationPermissionGranted = hasNotificationPermission(appContext, IDENTIFY_USER_CHANNEL_ID),
            promptPopsUp = notificationPopsUp(appContext, IDENTIFY_USER_CHANNEL_ID),
            runtimeStartDeferred = UnlockMonitoringRuntimeStatus.isDeferred(appContext),
            currentUser = settings.getCurrentUser(),
            moduleStates = DashboardDataRepository.collectionModules(appContext),
            notificationListenerGranted = hasNotificationListenerAccess(appContext),
            sharedDevice = settings.getSharedDevice(),
            sharingOwner = if (activeEnrollment) DeviceSharingReporter.ownerKey(appContext) else null,
        )
    }

    private fun renderRefresh(view: View, state: SettingsRefreshState) {
        view.findViewById<View>(R.id.settingsUnavailable).visibility = View.GONE
        val withdrawalState = state.withdrawal
        val activeEnrollment = state.activeEnrollment
        renderPlatformAccess(view, state.access, activeEnrollment)
        refreshingControls = true
        try {
            renderIdentificationControls(view, state)
            view.findViewById<MaterialSwitch>(R.id.notificationAccessSwitch).apply {
                val shown = notificationAccessControlShown(BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS,
                    activeEnrollment && withdrawalState == WithdrawalState.NONE, state.moduleStates)
                isEnabled = state.notificationListenerGranted ||
                    notificationAccessMayBeRequested(activeEnrollment, withdrawalState, state.moduleStates)
                visibility = if (shown) View.VISIBLE else View.GONE
                view.findViewById<View>(R.id.notificationAccessSwitchRow).visibility = visibility
                isChecked = state.notificationListenerGranted
            }
            view.findViewById<MaterialSwitch>(R.id.phoneSharedSwitch).apply {
                val shown = activeEnrollment && withdrawalState == WithdrawalState.NONE
                visibility = if (shown) View.VISIBLE else View.GONE
                view.findViewById<View>(R.id.phoneSharedSwitchRow).visibility = visibility
                bindSharingSwitch(requireActivity(), state.sharedDevice == true, state.sharingOwner, saving = { sharingSave = it }) {
                    if (isResumed && this@SettingsHomeFragment.view === view) refresh(view)
                }
            }
            val androidRows = view.findViewById<Panel>(R.id.androidSettingsPanel)
            view.findViewById<View>(R.id.androidSettingsHeading).visibility =
                if (androidRows.children.any { it.visibility == View.VISIBLE }) View.VISIBLE else View.GONE
        } finally {
            refreshingControls = false
        }
        if (state.access.monitoringAuthorized) {
            if (!DeviceUnlockMonitoringService.startAuthorizedService(requireContext().applicationContext)) {
                refresh(view)
            }
        } else {
            DeviceUnlockMonitoringService.stopService(requireContext().applicationContext)
        }
    }

    private fun renderIdentificationControls(view: View, state: SettingsRefreshState) {
        val userIdentificationRuntime = userIdentificationRuntimeState(
            authorized = state.userIdentificationAuthorized,
            preferenceEnabled = state.userIdentificationPreferenceEnabled,
            notificationPermissionGranted = state.notificationPermissionGranted,
            runtimeStartDeferred = state.runtimeStartDeferred,
            promptPopsUp = state.promptPopsUp,
        )
        val identification = state.moduleStates.firstOrNull { it.moduleId == AndroidCollectionSource.USER_IDENTIFICATION }
        val userIdentificationControls = userIdentificationControlState(
            activeEnrollment = state.activeEnrollment && state.withdrawal == WithdrawalState.NONE,
            sharedDevice = state.sharedDevice,
            studyAuthorized = state.userIdentificationAuthorized,
            participantEnabled = userIdentificationRuntime.effective,
            studyEnabled = identification?.serverEnabled == true,
            required = identification?.requiredApplied == true,
        )
        view.showIdentityRow(userIdentificationControls.visible,
            userIdentificationRuntime != UserIdentificationRuntimeState.OFF &&
                userIdentificationRuntime != UserIdentificationRuntimeState.RUNNING)
        view.findViewById<MaterialSwitch>(R.id.identifyUserSwitch).apply {
            visibility = if (userIdentificationControls.visible) View.VISIBLE else View.GONE
            isChecked = userIdentificationControls.switchChecked
            isEnabled = userIdentificationControls.switchEnabled
        }
        view.findViewById<TextView>(R.id.identifyUserStatus).apply {
            visibility = if (userIdentificationControls.visible) View.VISIBLE else View.GONE
            text = if (!state.userIdentificationAuthorized) getString(R.string.user_identification_unavailable)
            else getString(
                when (userIdentificationRuntime) {
                    UserIdentificationRuntimeState.NEEDS_NOTIFICATION_RECOVERY ->
                        R.string.identify_user_status_notification_recovery
                    UserIdentificationRuntimeState.START_DEFERRED -> R.string.identify_user_status_start_deferred
                    UserIdentificationRuntimeState.RUNNING_SILENT -> R.string.identify_user_status_silent
                    UserIdentificationRuntimeState.RUNNING -> R.string.identify_user_status_active
                    UserIdentificationRuntimeState.OFF -> R.string.identify_user_status_off
                },
            )
        }
        view.findViewById<ActionRow>(R.id.identifyUserNotificationSettingsButton).visibility =
            if (userIdentificationControls.visible &&
                (userIdentificationRuntime == UserIdentificationRuntimeState.NEEDS_NOTIFICATION_RECOVERY ||
                    userIdentificationRuntime == UserIdentificationRuntimeState.RUNNING_SILENT)
            ) View.VISIBLE else View.GONE
        val currentUser = state.currentUser
        view.findViewById<View>(R.id.deviceUserPanel).visibility =
            if (userIdentificationControls.deviceUserChoiceVisible) View.VISIBLE else View.GONE
        view.findViewById<RadioGroup>(R.id.deviceUserGroup).apply {
            check(
                when (DeviceUser.fromStored(currentUser)) {
                    DeviceUser.STUDY_PARTICIPANT -> R.id.deviceUserParticipant
                    DeviceUser.SOMEONE_ELSE -> R.id.deviceUserSomeoneElse
                    DeviceUser.NOT_SET, null -> R.id.deviceUserUnset
                },
            )
        }
    }

    private fun renderStudy(view: View, enrollment: DashboardEnrollment?, servers: List<UploadServerSummary>) {
        val server = servers.firstOrNull()
        view.findViewById<TextView>(R.id.settingsServerSummary).setText(when {
            enrollment == null -> R.string.dashboard_study_unavailable
            server == null -> R.string.summary_no_enrollment
            else -> R.string.summary_header
        })
        view.findViewById<ReadingGroup>(R.id.enrollmentFacts).apply {
            removeAllViews()
            if (enrollment != null && server != null) {
                activeEnrollmentSummary(enrollment.studyId, enrollment.participantId, server, context.copyResolver())
                    .forEach { (name, value) -> fact(getString(name), value, mono = name == R.string.summary_study_id) }
            }
            visibility = if (childCount == 0) View.GONE else View.VISIBLE
        }
        activeStudyPrivacyUrl = server?.privacyPolicyUrl
        activeStudyWithdrawalUrl = server?.withdrawalUrl
        view.findViewById<ActionRow>(R.id.studyWithdrawalSettingsButton).apply {
            visibility = if (activeStudyWithdrawalUrl == null) View.GONE else View.VISIBLE
            isEnabled = activeStudyWithdrawalUrl != null
        }
        view.findViewById<TextView>(R.id.studyPolicyEffectiveAt).apply {
            val effective = server?.policyEffectiveAt
            visibility = if (effective == null) View.GONE else View.VISIBLE
            text = effective?.let { getString(R.string.study_policy_effective_at, it) }
        }
        view.findViewById<ActionRow>(R.id.studyPrivacyPolicyButton).apply {
            visibility = if (activeStudyPrivacyUrl == null) View.GONE else View.VISIBLE
            isEnabled = activeStudyPrivacyUrl != null
        }
        bindServerList(view, servers)
    }

    private fun confirmNotificationAccess() {
        if (!BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS) return
        withNotificationAccessAllowed { activeModules ->
            val disclosure = notificationAccessDisclosure(activeModules, requireContext().copyResolver())
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(disclosure.title)
                .setMessage(disclosure.body)
                .setNegativeButton(android.R.string.cancel) { _, _ -> view?.let(::refresh) }
                .setPositiveButton(R.string.continue_action) { _, _ ->
                    // Consent or enrollment may have changed while the disclosure was open.
                    withNotificationAccessAllowed { openNotificationListenerSettings() }
                }
                .show()
        }
    }

    private fun openNotificationListenerSettings() {
        DeviceSettingsNavigator.open(requireContext(), Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    private fun withNotificationAccessAllowed(onAllowed: (Set<AndroidCollectionSource>) -> Unit) {
        val appContext = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch(storageFailureHandler()) {
            readDashboardCard({
                val moduleStates = CollectionLoopStore.of(appContext).loadAll().values
                if (notificationAccessMayBeRequested(
                    activeEnrollment = ResearchPersistenceGate.isActiveEnrollment(appContext),
                    withdrawalState = WithdrawalStateStore(appContext).state(),
                    moduleStates = moduleStates,
                )) {
                    activeNotificationAccessModules(moduleStates)
                } else {
                    emptySet()
                }
            }) { activeModules ->
                if (!activeModules.isNullOrEmpty()) {
                    onAllowed(activeModules)
                } else {
                    val message = if (activeModules == null) R.string.dashboard_settings_unavailable
                        else R.string.settings_notification_access_needs_module
                    Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
                    if (activeModules != null) view?.let(::refresh)
                }
            }
        }
    }

    private fun bindServerList(view: View, servers: List<UploadServerSummary>) {
        val container = view.findViewById<ReadingGroup>(R.id.settingsServerList)
        container.removeAllViews()
        servers.forEach { server ->
            val row = container.card()
            row.heading(server.name.ifBlank { getString(R.string.settings_study_server_details) })
            row.fact(getString(R.string.summary_connection), server.healthLabel)
            row.fact(getString(R.string.summary_origin), server.url, mono = true)
            row.link(getString(R.string.settings_study_server_details), 0) { openServer(server.id) }
            row.getChildAt(row.childCount - 1).id = R.id.openServerSettingsButton
            if (DistributionChannel.current() == DistributionChannel.RESEARCH) row.addView(MaterialButton(requireContext()).apply {
                text = getString(if (server.enabled) R.string.settings_pause_uploads else R.string.settings_enable_uploads)
                setOnClickListener { setServerEnabled(server.id, !server.enabled) }
            })
        }
    }

    private fun openServer(serverId: Long) {
        val intent = Intent(requireContext(), ServerEnrollmentActivity::class.java)
            .putExtra(ServerEnrollmentActivity.EXTRA_SERVER_ID, serverId)
        startActivity(intent)
    }

    private fun setServerEnabled(serverId: Long, enabled: Boolean) {
        viewLifecycleOwner.lifecycleScope.launch(storageFailureHandler()) {
            withContext(Dispatchers.IO) { participantStorageWrite {
                ResearchPersistenceGate
                    .setServerEnabled(requireContext().applicationContext, serverId, enabled)
            }.getOrThrow() }
            view?.let { refresh(it) }
        }
    }
}

private suspend fun <T : Any> readSettingsCard(read: () -> T, bind: (T?) -> Unit) {
    while (!readDashboardCard(read, bind)) delay(DASHBOARD_REFRESH_MS)
}

internal enum class IdentifyUserNotificationAction {
    PROCEED,
    REQUEST_RUNTIME,
    OPEN_SETTINGS,
}

internal fun identifyUserNotificationAction(
    sdkInt: Int,
    runtimePermissionGranted: Boolean,
    notificationsEnabled: Boolean,
): IdentifyUserNotificationAction = when {
    notificationsEnabled -> IdentifyUserNotificationAction.PROCEED
    sdkInt >= Build.VERSION_CODES.TIRAMISU && !runtimePermissionGranted ->
        IdentifyUserNotificationAction.REQUEST_RUNTIME
    else -> IdentifyUserNotificationAction.OPEN_SETTINGS
}

// A reminder can be enabled before the first survey has been scheduled.
internal fun studyRemindersEnabled(context: Context): Boolean {
    val settings = EnrollmentSettings(context)
    val server = ChronicleDb.getInstance(context).uploadServerDao().getConfiguredServer() ?: return false
    return configuredStudyModuleEnabled(server, settings.getStudyId(), settings.getParticipantId(),
        AndroidCollectionSource.QUESTIONNAIRE, appliedOperationalModules = AppliedOperationalModules.load(context, server))
}

internal fun reminderTimingVisible(active: Boolean, reminders: Boolean, supported: Boolean, sdk: Int) =
    active && reminders && supported && sdk >= 31

private fun renderPlatformAccess(view: View, access: SettingsAccessState, activeEnrollment: Boolean) {
    val remindersVisible = activeEnrollment && access.surveyReminderEnabled
    view.findViewById<View>(R.id.reminderTimingButton).visibility = if (reminderTimingVisible(
        activeEnrollment, access.surveyReminderEnabled, BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS, Build.VERSION.SDK_INT
    )) View.VISIBLE else View.GONE
    view.findViewById<TextView>(R.id.surveyNotificationStatus).apply {
        visibility = if (remindersVisible) View.VISIBLE else View.GONE
        setText(if (access.surveyNotificationGranted) R.string.survey_notifications_granted else R.string.survey_notifications_denied)
    }
    view.findViewById<View>(R.id.surveyNotificationSettingsButton).visibility =
        if (remindersVisible) View.VISIBLE else View.GONE
    view.findViewById<ActionRow>(R.id.batterySettingsButton).apply {
        visibility = if (activeEnrollment) View.VISIBLE else View.GONE
        showAccessAllowed(access.batteryExempt)
    }
    val oem = activeEnrollment && OemBackgroundGuidance.matches(Build.MANUFACTURER)
    view.findViewById<ActionRow>(R.id.oemSettingsButton).apply {
        visibility = if (oem) View.VISIBLE else View.GONE
        // Vendor autostart switches are not observable through Android's battery exemption.
        showAccessAllowed(false)
    }
}

private data class SettingsRefreshState(
    val withdrawal: WithdrawalState,
    val access: SettingsAccessState,
    val activeEnrollment: Boolean,
    val userIdentificationAuthorized: Boolean,
    val userIdentificationPreferenceEnabled: Boolean,
    val notificationPermissionGranted: Boolean,
    val promptPopsUp: Boolean,
    val runtimeStartDeferred: Boolean,
    val currentUser: String?,
    val moduleStates: List<CollectionModuleState>,
    val notificationListenerGranted: Boolean,
    /** Whether anyone else uses the device, as the participant last said; null before any answer. */
    val sharedDevice: Boolean?,
    val sharingOwner: String?,
)

private data class SettingsAccessState(
    val surveyReminderEnabled: Boolean,
    val surveyNotificationGranted: Boolean,
    val batteryExempt: Boolean,
    val monitoringAuthorized: Boolean,
)

/** Exactly one user-identification runtime mode; [effective] means the prompt service runs. */
internal enum class UserIdentificationRuntimeState(val effective: Boolean) {
    OFF(false),
    NEEDS_NOTIFICATION_RECOVERY(false),
    START_DEFERRED(false),
    /** Running, but the prompt channel is Silent or not "Pop on screen": prompts land unseen in the shade. */
    RUNNING_SILENT(true),
    RUNNING(true),
}

internal fun userIdentificationRuntimeState(
    authorized: Boolean,
    preferenceEnabled: Boolean,
    notificationPermissionGranted: Boolean,
    runtimeStartDeferred: Boolean = false,
    promptPopsUp: Boolean = true,
): UserIdentificationRuntimeState = when {
    !authorized || !preferenceEnabled -> UserIdentificationRuntimeState.OFF
    !notificationPermissionGranted -> UserIdentificationRuntimeState.NEEDS_NOTIFICATION_RECOVERY
    runtimeStartDeferred -> UserIdentificationRuntimeState.START_DEFERRED
    !promptPopsUp -> UserIdentificationRuntimeState.RUNNING_SILENT
    else -> UserIdentificationRuntimeState.RUNNING
}

internal data class UserIdentificationControlState(
    val visible: Boolean,
    val switchEnabled: Boolean,
    /** The device-user panel: its answer labels collection only while the participant's switch is on. */
    val deviceUserChoiceVisible: Boolean,
) {
    val switchChecked: Boolean get() = deviceUserChoiceVisible
}

/** The local toggle narrows authenticated study scope; it can never make the controls authoritative. */
internal fun userIdentificationControlState(
    activeEnrollment: Boolean,
    studyAuthorized: Boolean,
    participantEnabled: Boolean,
    sharedDevice: Boolean?,
    studyEnabled: Boolean = studyAuthorized,
    required: Boolean = false,
): UserIdentificationControlState {
    val visible = activeEnrollment && sharedDevice == true && studyEnabled
    val available = visible && studyAuthorized
    return UserIdentificationControlState(
        visible = visible,
        switchEnabled = available && !required,
        deviceUserChoiceVisible = available && (required || participantEnabled),
    )
}

internal fun activeEnrollmentSummary(
    studyId: UUID?,
    participantId: String,
    server: UploadServerSummary,
    copy: CopyResolver,
): List<Pair<Int, String>> {
    fun s(id: Int) = copy(id, emptyArray())
    return buildList {
        add(R.string.summary_study_id to (studyId?.toString() ?: s(R.string.overview_no_study)))
        add(R.string.summary_participant to participantId.ifBlank { s(R.string.summary_unavailable) })
        server.responsibleInstitution?.takeIf(String::isNotBlank)?.let { add(R.string.summary_institution to it) }
        server.researchContact?.takeIf(String::isNotBlank)?.let { add(R.string.summary_contact to it) }
        server.disclosureVersion?.takeIf(String::isNotBlank)?.let { add(R.string.summary_disclosure_version to it) }
        add(R.string.summary_uploads to s(server.uploadsLabel))
    }
}

internal fun notificationAccessMayBeRequested(
    activeEnrollment: Boolean,
    withdrawalState: WithdrawalState,
    moduleStates: Collection<CollectionModuleState>,
): Boolean =
    activeEnrollment &&
        withdrawalState == WithdrawalState.NONE &&
        !CollectionModuleState.collectionHalted(moduleStates) &&
        activeNotificationAccessModules(moduleStates).isNotEmpty()

internal fun activeNotificationAccessModules(
    moduleStates: Collection<CollectionModuleState>,
): Set<AndroidCollectionSource> = activePermissionModules(moduleStates)
    .filter { ModulePermissions.needsKind(listOf(it), PermissionKind.NOTIFICATION_LISTENER) }
    .toSet()

private fun identificationFailureMessage(appContext: Context, settings: EnrollmentSettings): Int {
    val enrolled = settings.isEnrolledOrThrow() &&
        settings.getParticipationStatus() == ParticipationStatus.ENROLLED &&
        WithdrawalStateStore(appContext).stateOrThrow() == WithdrawalState.NONE
    return when {
        !enrolled -> R.string.settings_control_needs_enrollment
        StorageAdmission.isPaused(appContext) -> R.string.settings_control_storage_paused
        !settings.isUserIdentificationStudyAuthorized() ||
            !CollectionGate.collects(appContext, AndroidCollectionSource.USER_IDENTIFICATION) ->
            R.string.settings_identification_unavailable
        else -> R.string.settings_identification_save_failed
    }
}
