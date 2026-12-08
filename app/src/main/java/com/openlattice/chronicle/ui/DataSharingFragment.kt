package com.openlattice.chronicle.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.graphics.Paint
import android.graphics.Rect
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.fragment.app.Fragment
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.MainActivity
import com.openlattice.chronicle.R
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.ConsentTrigger
import com.openlattice.chronicle.collection.DistributionSpecialAccess
import com.openlattice.chronicle.collection.HealthConnectRecordType
import com.openlattice.chronicle.collection.permissions.PermissionKind
import com.openlattice.chronicle.collection.capability.CapabilityEnvironment
import com.openlattice.chronicle.collection.capability.CollectionCapability
import com.openlattice.chronicle.collection.capability.CollectionCapabilityResolver
import com.openlattice.chronicle.collection.capability.activeModulePermissionStatus
import com.openlattice.chronicle.collection.device.HealthConnectScopeStore
import com.openlattice.chronicle.collection.state.CollectionConsentCopy
import com.openlattice.chronicle.collection.state.CollectionLoopCoordinator
import com.openlattice.chronicle.collection.state.CollectionLoopStore
import com.openlattice.chronicle.collection.state.CollectionModulePhase
import com.openlattice.chronicle.collection.state.CollectionModuleState
import com.openlattice.chronicle.collection.state.CollectionOrientationActivity
import com.openlattice.chronicle.collection.state.CollectionStateMachine
import com.openlattice.chronicle.collection.state.ParticipantDecision
import com.openlattice.chronicle.collection.state.ConsentPlan
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.collection.state.StorageAdmission
import com.openlattice.chronicle.sensors.SensorTypeMapping
import com.openlattice.chronicle.utils.DeviceSettingsNavigator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.openlattice.chronicle.collection.settings.SENSOR_SOURCES

/**
 * The "Data Sharing" tab (per-module consent design §7) — the persistent management surface
 * for consent-gated collection. Two sections:
 *  - **App & Device Usage**: the non-sensor gated modules (usage, device lifecycle, battery).
 *    Optional modules toggle freely (ACCEPT ↔ DECLINE, reported as a PARTICIPANT_TOGGLE);
 *    required modules are locked while enrolled; uninstall is the participant-facing withdrawal path that
 *    stops all collection and requests deletion. `android_user_identification` is **not** here: it is not a data-collection
 *    consent choice but a shared-device setting (Settings → Identify user), which routes
 *    notifications/surveys to the right person; it is controlled by the `identify_user`
 *    preference, independent of collection consent.
 *  - **Sensors**: the former Sensors tab, folded in as a section (local per-sensor toggles).
 */
class DataSharingFragment : Fragment(R.layout.fragment_data_sharing) {
    private val moduleReview: ModuleDisclosureReview by viewModels()
    private val moduleReviewLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        moduleReview.onResult(requireContext().applicationContext, result.resultCode, result.data)
    }
    internal val access = DataSharingAccessRequests(this, { moduleReview }, ::startRefresh)
    private var refreshJob: Job? = null
    private val moduleRows = mutableMapOf<AndroidCollectionSource, LinearLayout>()
    private val attentionRows = mutableMapOf<Pair<AndroidCollectionSource, Boolean>, View>()

    override fun onDestroyView() {
        moduleRows.clear()
        access.clearViews()
        attentionRows.clear()
        super.onDestroyView()
    }

    private var capabilities: Map<AndroidCollectionSource, CollectionCapability> = emptyMap()
    private var participationStop: ParticipationStop? = null
    private var collectionPauseMessage: String? = null
    private var capabilityEnvironment: CapabilityEnvironment? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        access.restore(savedInstanceState)
        moduleReview.completion.observe(viewLifecycleOwner) { completion ->
            if (completion == null) return@observe
            moduleReview.completion.value = null
            viewLifecycleOwner.lifecycleScope.launch(storageFailureHandler()) {
                refreshAfterDecision(completion.result.getOrThrow(), completion.accepted)
            }
        }
        moduleReview.resumePending(requireContext().applicationContext)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        access.save(outState)
    }

    override fun onResume() {
        super.onResume()
        startRefresh()
        // FragmentManager also executes transactions while dispatching onResume.
        view?.post { access.continuePermissionFollowUp() }
    }

    private fun startRefresh() {
        refreshJob?.cancel()
        capabilityEnvironment = null
        refreshJob = viewLifecycleOwner.lifecycleScope.launch(storageFailureHandler()) {
            while (true) {
                refreshSections(requireView()) {
                    access.onModulesRead()
                }
                delay(DASHBOARD_REFRESH_MS)
            }
        }
    }

    override fun onPause() {
        refreshJob?.cancel()
        refreshJob = null
        capabilityEnvironment = null
        super.onPause()
    }

    private suspend fun refreshSections(view: View, onModulesRead: () -> Unit) {
        val app = requireContext().applicationContext
        val cachedEnvironment = capabilityEnvironment
        var states: List<CollectionModuleState>? = null
        readDashboardCard({
            SharingRead(
                DashboardDataRepository.collectionModules(app),
                DashboardDataRepository.enrollment(app).stop,
                cachedEnvironment ?: CollectionCapabilityResolver.snapshot(app),
                StorageAdmission.isPaused(app),
            )
        }) { state ->
            if (state == null) {
                reconcileRows(view.findViewById(R.id.appUsageModuleList), emptyList())
                reconcileRows(view.findViewById(R.id.pendingRequiredList), emptyList())
                reconcileRows(view.findViewById(R.id.sensorToggleList), emptyList())
                view.findViewById<View>(R.id.sensorsSummary).visibility = View.GONE
                view.findViewById<TextView>(R.id.dataSharingPausedBanner).apply {
                    setText(R.string.collection_status_unavailable)
                    visibility = View.VISIBLE
                }
            } else {
                states = state.modules
                capabilityEnvironment = state.environment
                capabilities = computeCapabilities(requireContext(), state.modules, state.environment)
                access.permissionStatus = activeModulePermissionStatus(state.modules, state.environment)
                participationStop = state.stop
                collectionPauseMessage = collectionPauseReason(state.storagePaused, state.modules)?.let(::getString)
                bindAppUsage(view, state.modules, state.storagePaused)
                onModulesRead()
            }
        }
        val modules = states ?: return
        readDashboardCard({ DashboardDataRepository.sensors(app) }) { sensors ->
            if (sensors != null) {
                bindSensors(view, modules, sensors)
            } else {
                reconcileRows(view.findViewById(R.id.sensorToggleList), emptyList())
                view.findViewById<TextView>(R.id.sensorsSummary).apply {
                    setText(R.string.dashboard_sensors_unavailable)
                    visibility = View.VISIBLE
                }
            }
        }
    }

    private data class SharingRead(
        val modules: List<CollectionModuleState>,
        val stop: ParticipationStop?,
        val environment: CapabilityEnvironment,
        val storagePaused: Boolean,
    )

    // ----- App & Device Usage section -----

    private fun bindAppUsage(view: View, states: List<CollectionModuleState>, storagePaused: Boolean) {
        val list = view.findViewById<LinearLayout>(R.id.appUsageModuleList)
        val rows = mutableListOf<View>()
        val byId = states.associateBy { it.moduleId }
        // A consent-gated module is inert until the OS grants its permission too — surface a
        // "Grant access" affordance at the top whenever an active module is still missing one
        // (ACTIVITY_RECOGNITION for activity/sleep/step-counter; the Health Connect grant for health;
        // notification access for notifications; the accessibility service for interaction).
        access.addPermissionAffordances(rows)
        appUsageModulesToShow(byId).forEach { moduleId ->
            rows.add(moduleRow(moduleId, byId[moduleId]))
        }
        reconcileRows(list, rows)
        bindPausedBanner(view, states, storagePaused)
    }

    /**
     * The non-sensor consent-gated modules to show, derived from
     * [CollectionStateMachine.ACK_GATED_MODULES] and all requested unavailable sources.
     */
    private fun appUsageModulesToShow(
        byId: Map<AndroidCollectionSource, CollectionModuleState>,
    ): List<AndroidCollectionSource> {
        val sensors = SENSOR_SOURCES.toSet()
        return byId.values
            .filter { it.unavailable || (it.serverEnabled && it.moduleId in CollectionStateMachine.ACK_GATED_MODULES) }
            .map { it.moduleId }
            .filterNot { it in sensors }
            .sortedBy { APP_USAGE_OPTIONAL_ORDER.indexOf(it).let { i -> if (i < 0) Int.MAX_VALUE else i } }
    }

    /**
     * Surfaces the study-required modules the participant has not accepted (per-module consent
     * design §5). Two cases:
     *  - **Grace window** (UNDECIDED): the study just required these; already-accepted modules
     *    keep collecting. Each row offers **Accept** (keep sharing) and **Decline**.
     *  - **Halted** (DECLINED): the participant declined a required module, so ALL collection
     *    is paused. The banner says so; each declined row offers **Accept** to resume.
     * Hidden entirely when no required module needs attention.
     */
    private fun bindPausedBanner(view: View, states: List<CollectionModuleState>, storagePaused: Boolean) {
        val banner = view.findViewById<TextView>(R.id.dataSharingPausedBanner)
        val pendingList = view.findViewById<LinearLayout>(R.id.pendingRequiredList)
        val attention = states.filter { it.requiredButNotAccepted }
        val anyDeclined = attention.any { it.requiredAndDeclined }
        reconcileRows(pendingList, attention.map { attentionRow(it) })
        banner.text = if (storagePaused) getString(R.string.collection_paused_storage) else if (anyDeclined) {
            val names = moduleNames(requireContext(), attention.filter { it.requiredAndDeclined })
            getString(R.string.ds_paused_declined, names)
        } else if (attention.isNotEmpty()) {
            getString(R.string.ds_now_requires, moduleNames(requireContext(), attention))
        } else ""
        banner.visibility = if (banner.text.isEmpty()) View.GONE else View.VISIBLE
        banner.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        pendingList.visibility = if (attention.isEmpty()) View.GONE else View.VISIBLE
    }

    /**
     * A required-module attention row in the consolidated list. A still-undecided module
     * (grace window) offers Accept + Decline; an already-declined module (halt active) offers
     * only Accept (to resume — it is already declined).
     */
    private fun attentionRow(state: CollectionModuleState): View {
        val moduleId = state.moduleId
        val moduleLabel = CollectionConsentCopy.label(requireContext(), moduleId)
        val isDeclined = state.requiredAndDeclined
        val key = moduleId to isDeclined
        attentionRows[key]?.let { return it }
        val row = newModuleRow(requireContext())
        val label = TextView(requireContext()).apply {
            text = getString(
                R.string.ds_module_row,
                moduleLabel,
                getString(if (isDeclined) R.string.ds_declined_paused else R.string.ds_required_by_study),
            )
            setTextColor(resources.getColor(R.color.chronicle_text_primary, null))
            setTextAppearance(R.style.Chronicle_Body)
            minLines = 2
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(label)
        if (!isDeclined) {
            val decline = MaterialButton(requireContext()).apply {
                text = getString(R.string.ds_decline)
                minHeight = resources.getDimensionPixelSize(R.dimen.chronicle_touch_target)
                contentDescription = getString(R.string.ds_decline_cd, moduleLabel)
                setOnClickListener { onRejectRequired(moduleId) }
            }
            row.addView(decline)
        }
        val accept = MaterialButton(requireContext()).apply {
            text = getString(R.string.ds_accept)
            minHeight = resources.getDimensionPixelSize(R.dimen.chronicle_touch_target)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = resources.getDimensionPixelSize(R.dimen.eq_space_2)
            }
            contentDescription = getString(R.string.ds_accept_cd, moduleLabel)
            setOnClickListener { onAcceptRequired(moduleId) }
        }
        row.addView(accept)
        attentionRows[key] = row
        return row
    }

    private fun onAcceptRequired(moduleId: AndroidCollectionSource) {
        if (BuildConfig.HAS_HEALTH_CONNECT && moduleId == AndroidCollectionSource.HEALTH_CONNECT) {
            confirmExactHealthConnectScope(
                onConfirmed = { reviewedScope ->
                    applyRequiredDecision(
                        accepted = setOf(moduleId),
                        declined = emptySet(),
                        reviewedHealthConnectScope = reviewedScope,
                    )
                },
            )
        } else {
            reviewModule(moduleId)
        }
    }

    private fun onRejectRequired(moduleId: AndroidCollectionSource) =
        applyRequiredDecision(accepted = emptySet(), declined = setOf(moduleId))

    private fun applyRequiredDecision(
        accepted: Set<AndroidCollectionSource>,
        declined: Set<AndroidCollectionSource>,
        reviewedHealthConnectScope: Set<HealthConnectRecordType>? = null,
    ) {
        viewLifecycleOwner.lifecycleScope.launch(storageFailureHandler()) {
            val locallyApplied = withContext(Dispatchers.IO) { participantStorageWrite {
                // A re-decision driven by a study setting change (per-module consent design
                // §3.3 — SETTINGS_CHANGE). Accepting resumes collection; declining trips the
                // global halt. Either way the gate re-evaluates, so refresh both sections.
                val coordinator = CollectionLoopCoordinator(requireContext().applicationContext)
                if (reviewedHealthConnectScope != null) {
                    coordinator.applyReviewedHealthConnectAcceptance(
                        reviewedHealthConnectScope,
                        ConsentTrigger.SETTINGS_CHANGE,
                    )
                } else {
                    coordinator.applyDecisions(
                        accepted = accepted,
                        declined = declined,
                        trigger = ConsentTrigger.SETTINGS_CHANGE,
                    )
                    true
                }
            }.getOrThrow() }
            refreshAfterDecision(locallyApplied, accepted.isNotEmpty())
        }
    }

    private fun moduleRow(moduleId: AndroidCollectionSource, state: CollectionModuleState?): View {
        val capability = capabilities[moduleId]
        val unavailable = state?.unavailable == true
        val moduleLabel = if (unavailable) CollectionConsentCopy.unavailableLabel(requireContext(), moduleId)
            else CollectionConsentCopy.label(requireContext(), moduleId)
        // `collectedByStudy` true smart-casts `state` non-null, so the inner reads need no ?..
        val collectedByStudy = state?.serverEnabled == true
        // A required module reads as ON+locked only once accepted; a required-but-not-yet-
        // accepted module is paused (Accept lives in the consolidated list above), so its
        // switch shows OFF and non-interactive here.
        val optional = collectedByStudy && !state.requiredApplied
        val checked = state?.collectsWhenEnrolled == true

        val row = moduleRows[moduleId] ?: newModuleRow(requireContext())

        val status = if (unavailable) getString(R.string.ds_status_device_unavailable) else collectionRowStatusText(
            state, true, capability, ::getString, CollectionStopState(participationStop, collectionPauseMessage), R.string.ds_status_off,
        )
        val label = moduleRowLabel(row, getString(R.string.ds_module_row, moduleLabel, status))
        if (label.parent == null) row.addView(label)
        bindAccessLink(label, state.takeUnless { unavailable }, capability)
        moduleRows[moduleId] = row
        if (unavailable) {
            row.getChildAt(1)?.let(row::removeView)
            return row
        }

        // Required + not-collected modules show a read-only switch reflecting state; only an
        // optional, study-enabled module is interactive (the participant may turn it on/off).
        val switch = moduleRowSwitch(row, getString(R.string.ds_module_toggle_cd, moduleLabel),
            optional && (checked || capability == null || capability.canCollectNow || capability.canRequestAccess),
            checked)
        if (optional) {
            // Order matters: set isChecked above BEFORE attaching the listener so binding does
            // not fire a spurious decision.
            bindOptionalToggle(switch, moduleId)
        }
        if (switch.parent == null) row.addView(switch)
        return row
    }

    private fun bindAccessLink(label: TextView, state: CollectionModuleState?, capability: CollectionCapability?) {
        val environment = capabilityEnvironment
        val action: (() -> Unit)? = when {
            state?.accepted != true || capability?.canRequestAccess != true || participationStop != null ||
                collectionPauseMessage != null || environment == null -> null
            state.moduleId == AndroidCollectionSource.USER_IDENTIFICATION -> ({
                val host = activity as? MainActivity
                host?.selectTab(R.id.nav_settings)
                host?.findViewById<View>(R.id.identifyUserSwitch)?.let { toggle ->
                    toggle.post { toggle.requestRectangleOnScreen(Rect(0, 0, toggle.width, toggle.height)) }
                }
            })
            else -> {
                val status = activeModulePermissionStatus(listOf(state), environment)
                if (status.hasMissing) ({ access.requestMissingPermissions(status = status) }) else null
            }
        }
        label.setOnClickListener(action?.let { View.OnClickListener { it() } })
        label.isClickable = action != null
        label.isFocusable = action != null
        label.paintFlags = if (action != null) label.paintFlags or Paint.UNDERLINE_TEXT_FLAG
            else label.paintFlags and Paint.UNDERLINE_TEXT_FLAG.inv()
    }

    private fun bindOptionalToggle(switch: MaterialSwitch, moduleId: AndroidCollectionSource) {
        switch.setOnCheckedChangeListener { _, on ->
            switch.setOnCheckedChangeListener(null)
            switch.isChecked = !on
            if (BuildConfig.HAS_HEALTH_CONNECT && on && moduleId == AndroidCollectionSource.HEALTH_CONNECT) {
                switch.isEnabled = false
                confirmExactHealthConnectScope(
                    onConfirmed = { reviewedScope ->
                        onToggleOptional(
                            moduleId,
                            on = true,
                            switch,
                            reviewedHealthConnectScope = reviewedScope,
                        )
                    },
                    onCancelled = {
                        switch.isEnabled = true
                        bindOptionalToggle(switch, moduleId)
                    },
                )
            } else if (on) {
                bindOptionalToggle(switch, moduleId)
                reviewModule(moduleId)
            } else {
                onToggleOptional(moduleId, on, switch)
            }
        }
    }

    private fun reviewModule(moduleId: AndroidCollectionSource) {
        if (moduleReview.pending != null) return
        val appContext = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch(storageFailureHandler()) {
            val pending = withContext(Dispatchers.IO) {
                val state = CollectionLoopStore.of(appContext).loadAll()[moduleId] ?: return@withContext null
                val owner = ResearchPersistenceGate.captureOwner(appContext) ?: return@withContext null
                PendingModuleReview(state, ResearchErasureFence.enrollmentKey(owner))
            } ?: return@launch
            if (!pending.state.serverEnabled || moduleReview.pending != null) return@launch
            moduleReview.pending = pending
            moduleReviewLauncher.launch(CollectionOrientationActivity.intent(requireContext(), ConsentPlan(
                required = if (pending.state.requiredApplied) listOf(moduleId) else emptyList(),
                optional = if (pending.state.requiredApplied) emptyList() else listOf(moduleId),
            )))
        }
    }

    /** Re-consent must name the exact persisted study scope before reopening the module gate. */
    private fun confirmExactHealthConnectScope(
        onConfirmed: (Set<HealthConnectRecordType>) -> Unit,
        onCancelled: () -> Unit = {},
    ) {
        val scope = runCatching { HealthConnectScopeStore.of(requireContext()).read() }
            .getOrElse { emptySet() }
        if (scope.isEmpty()) {
            Toast.makeText(
                requireContext(),
                getString(R.string.ds_hc_scope_unavailable),
                Toast.LENGTH_LONG,
            ).show()
            onCancelled()
            return
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.ds_hc_review_title)
            .setMessage(
                healthConnectReconsentMessage(requireContext(), scope),
            )
            .setNegativeButton(android.R.string.cancel) { _, _ -> onCancelled() }
            .setOnCancelListener { onCancelled() }
            .setPositiveButton(R.string.ds_hc_accept_scope) { _, _ -> onConfirmed(scope) }
            .show()
    }

    private fun onToggleOptional(
        moduleId: AndroidCollectionSource,
        on: Boolean,
        switch: MaterialSwitch,
        reviewedHealthConnectScope: Set<HealthConnectRecordType>? = null,
    ) {
        switch.isEnabled = false
        viewLifecycleOwner.lifecycleScope.launch(storageFailureHandler()) {
            val locallyApplied = withContext(Dispatchers.IO) { participantStorageWrite {
                val coordinator = CollectionLoopCoordinator(requireContext().applicationContext)
                if (reviewedHealthConnectScope != null) {
                    coordinator.applyReviewedHealthConnectAcceptance(
                        reviewedHealthConnectScope,
                        ConsentTrigger.PARTICIPANT_TOGGLE,
                    )
                } else {
                    coordinator.applyDecisions(
                        accepted = if (on) setOf(moduleId) else emptySet(),
                        declined = if (on) emptySet() else setOf(moduleId),
                        trigger = ConsentTrigger.PARTICIPANT_TOGGLE,
                    )
                    true
                }
            }.getOrThrow() }
            refreshAfterDecision(locallyApplied, on)
        }
    }

    private suspend fun refreshAfterDecision(locallyApplied: Boolean, accepted: Boolean) {
        view?.let { current ->
            refreshSections(current) {
                if (accepted && locallyApplied) access.requestMissingPermissions()
            }
        }
        if (!locallyApplied) {
            Toast.makeText(requireContext(), R.string.ds_policy_changed, Toast.LENGTH_LONG).show()
        }
    }

    // ----- Sensors section -----
    //
    // Each study-enabled sensor has its own consent row. Streaming sensors show the study's rate
    // and duty cycle. Persistent sensors describe when readings are recorded.

    private fun bindSensors(view: View, states: List<CollectionModuleState>, sensors: SensorDashboardSummary) {
        val byId = states.associateBy { it.moduleId }
        val available = sensors.available.toSet()
        val requestedSensorModules = SENSOR_SOURCES.filter { moduleId ->
            byId[moduleId]?.let { it.serverEnabled || it.unavailable } == true
        }
        val sectionTitle = view.findViewById<TextView>(R.id.sensorsSectionTitle)
        val summary = view.findViewById<TextView>(R.id.sensorsSummary)
        val list = view.findViewById<LinearLayout>(R.id.sensorToggleList)
        if (requestedSensorModules.isEmpty()) {
            sectionTitle.visibility = View.GONE
            summary.visibility = View.GONE
            list.visibility = View.GONE
            reconcileRows(list, emptyList())
            return
        }
        sectionTitle.visibility = View.VISIBLE
        list.visibility = View.VISIBLE
        summary.visibility = View.GONE

        val rows = mutableListOf<View>()
        // Ontology order (SENSOR_SOURCES): the same order the enrollment wizard and the web study form
        // (chronicle-web study-constants.ts) present, not an alphabetical scramble.
        requestedSensorModules.forEach { moduleId ->
            val sensor = moduleId.sensorType ?: return@forEach
            rows.add(sensorModuleRow(sensor, moduleId, byId[moduleId], sensor in available, sensors))
        }
        reconcileRows(list, rows)
    }

    /**
     * One sensor module's Data Sharing row — the per-sensor analogue of [moduleRow]. The toggle
     * accepts / declines that single sensor module (the same [onToggleOptional] path the usage
     * modules use). The recording line describes the sensor's collection mode.
     */
    private fun sensorModuleRow(
        sensor: AndroidSensorType,
        moduleId: AndroidCollectionSource,
        state: CollectionModuleState?,
        isAvailable: Boolean,
        sensors: SensorDashboardSummary,
    ): View {
        val collectedByStudy = state?.serverEnabled == true
        val optional = collectedByStudy && !state.requiredApplied
        val checked = state?.collectsWhenEnrolled == true
        val unavailable = state?.unavailable == true || !isAvailable
        val moduleLabel = if (state?.unavailable == true) CollectionConsentCopy.unavailableLabel(requireContext(), moduleId)
            else CollectionConsentCopy.label(requireContext(), moduleId)

        val row = moduleRows[moduleId] ?: newModuleRow(requireContext())

        val label = moduleRowLabel(row, getString(
            R.string.ds_module_row,
            moduleLabel,
            sensorStatusText(moduleId, state, isAvailable) + sensorRecordingLine(sensor, collectedByStudy && isAvailable, sensors),
        ))
        if (label.parent == null) row.addView(label)
        bindAccessLink(label, state.takeUnless { unavailable }, capabilities[moduleId])
        moduleRows[moduleId] = row
        if (unavailable) {
            row.getChildAt(1)?.let(row::removeView)
            return row
        }

        val switch = moduleRowSwitch(row,
            getString(R.string.ds_sensor_toggle_cd, CollectionConsentCopy.label(requireContext(), moduleId)),
            optional, checked)
        if (optional) {
            // Order matters: set isChecked above BEFORE attaching the listener so binding does not
            // fire a spurious decision. Turning a sensor on reviews its disclosure like any module.
            bindOptionalToggle(switch, moduleId)
        }
        if (switch.parent == null) row.addView(switch)
        return row
    }

    private fun sensorStatusText(
        moduleId: AndroidCollectionSource,
        state: CollectionModuleState?,
        isAvailable: Boolean,
    ): String = sensorCollectionStatusText(
        state, isAvailable, capabilities[moduleId], ::getString,
        CollectionStopState(participation = participationStop, requiredModuleMessage = collectionPauseMessage),
    )

    private companion object {
        /**
         * Always-shown non-sensor consent modules. The Who is using the device row appears when
         * the study requests it. Its consent switch is separate from Identify device user in Settings.
         */
        private val APP_USAGE_OPTIONAL_ORDER = buildList {
            add(AndroidCollectionSource.USAGE_EVENTS)
            add(AndroidCollectionSource.DEVICE_LIFECYCLE)
            add(AndroidCollectionSource.BATTERY)
            add(AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS)
            if (BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS) {
                add(AndroidCollectionSource.ACCESSIBILITY_INTERACTION)
                add(AndroidCollectionSource.AUDIO_ACTIVITY)
                add(AndroidCollectionSource.AUDIO_CONTENT)
                add(AndroidCollectionSource.NOTIFICATION_ACTIVITY)
                add(AndroidCollectionSource.SLEEP_SEGMENTS)
                add(AndroidCollectionSource.ACTIVITY_RECOGNITION)
            }
            if (BuildConfig.HAS_HEALTH_CONNECT) add(AndroidCollectionSource.HEALTH_CONNECT)
            add(AndroidCollectionSource.CONNECTIVITY)
            if (BuildConfig.HAS_APP_NETWORK_USAGE) add(AndroidCollectionSource.APP_NETWORK_USAGE)
            add(AndroidCollectionSource.DEVICE_SETTINGS)
        }
    }
}

/** The same disclosure survives recreation and blocks the background questions until it is answered. */
class CollectionAccessDisclosureDialog : DialogFragment() {
    private var openedSettings = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val args = requireArguments()
        val kind = PermissionKind.valueOf(checkNotNull(args.getString(KIND)))
        val healthTypes = args.getStringArrayList(HEALTH_TYPES).orEmpty().map(HealthConnectRecordType::valueOf).toSet()
        val builder = MaterialAlertDialogBuilder(requireContext())
        when (kind) {
            PermissionKind.USAGE_ACCESS -> builder.setTitle(R.string.usage_access_disclosure_title)
                .setMessage(R.string.usage_access_disclosure_body)
            PermissionKind.NOTIFICATION_LISTENER -> {
                val modules = args.getStringArrayList(NOTIFICATION_MODULES).orEmpty().mapNotNull(AndroidCollectionSource::fromIdOrNull)
                val disclosure = notificationAccessDisclosure(modules, requireContext().copyResolver())
                builder.setTitle(disclosure.title).setMessage(disclosure.body)
            }
            PermissionKind.HEALTH_CONNECT -> {
                val labels = healthTypes.sortedBy { it.ordinal }
                    .joinToString(", ") { getString(CollectionConsentCopy.healthConnectRecordLabel(it)) }
                builder.setTitle(R.string.health_connect_disclosure_title)
                    .setMessage(getString(R.string.health_connect_disclosure_body, labels))
            }
            PermissionKind.ACCESSIBILITY -> builder.setTitle(args.getInt(TITLE)).setMessage(args.getInt(BODY))
            else -> error("Unsupported access disclosure kind")
        }
        return builder.setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.continue_action) { _, _ ->
                openedSettings = when (kind) {
                    PermissionKind.USAGE_ACCESS -> DeviceSettingsNavigator.open(requireContext(), Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                    PermissionKind.NOTIFICATION_LISTENER -> DeviceSettingsNavigator.open(requireContext(),
                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    PermissionKind.HEALTH_CONNECT -> parentFragmentManager.fragments.filterIsInstance<DataSharingFragment>()
                        .firstOrNull()?.access?.openHealthConnectAccess(healthTypes) == true
                    PermissionKind.ACCESSIBILITY -> DistributionSpecialAccess.openInteractionAccessibilitySettings(requireContext())
                }
            }.create()
    }

    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        if (!openedSettings && arguments?.getBoolean(CONTINUES_STARTUP) == true) {
            (activity as? MainActivity)?.askNextAfterNotifications()
        }
    }

    companion object {
        const val TAG = "collectionAccessDisclosure"
        private const val KIND = "kind"
        private const val CONTINUES_STARTUP = "continues_startup"
        private const val NOTIFICATION_MODULES = "notification_modules"
        private const val HEALTH_TYPES = "health_types"
        private const val TITLE = "title"
        private const val BODY = "body"

        internal fun show(
            fragment: Fragment,
            kind: PermissionKind,
            continuesStartup: Boolean = false,
            notificationModules: Set<AndroidCollectionSource> = emptySet(),
            healthTypes: Set<HealthConnectRecordType> = emptySet(),
            disclosureResources: Pair<Int, Int>? = null,
        ) {
            if ((fragment as? DataSharingFragment)?.access?.startupAccessRequestOpen == true ||
                fragment.parentFragmentManager.findFragmentByTag(TAG) != null) return
            (fragment.activity as? MainActivity)?.onCollectionAccessRequested()
            CollectionAccessDisclosureDialog().apply {
                arguments = Bundle().apply {
                    putString(KIND, kind.name)
                    putBoolean(CONTINUES_STARTUP, continuesStartup)
                    putStringArrayList(NOTIFICATION_MODULES, ArrayList(notificationModules.map { it.id }))
                    putStringArrayList(HEALTH_TYPES, ArrayList(healthTypes.map { it.name }))
                    disclosureResources?.let { (title, body) -> putInt(TITLE, title); putInt(BODY, body) }
                }
            }.showNow(fragment.parentFragmentManager, TAG)
        }
    }
}

internal fun healthConnectReconsentMessage(context: Context, recordTypes: Set<HealthConnectRecordType>): String {
    val template = CollectionConsentCopy.consentTemplate(context, AndroidCollectionSource.HEALTH_CONNECT, recordTypes)
    return buildString {
        append("${context.getString(R.string.ds_hc_reads_only)}\n\n")
        append(template.whatItCollects.joinToString("\n") { "• $it" })
        append("\n\n${context.getString(R.string.ds_hc_will_not_read)}\n")
        append(template.whatItDoesNotCollect.joinToString("\n") { "• $it" })
        if (template.caveats.isNotEmpty()) {
            append("\n\n")
            append(template.caveats.joinToString("\n\n"))
        }
    }
}

internal data class NotificationAccessDisclosure(
    val title: String,
    val affordanceMessage: String,
    val body: String,
)

/**
 * Prominent disclosure for Android's broad Notification access privilege. Audio Status and Audio
 * Metadata use that privilege only to observe media-session state; Notification Activity is the
 * separate consent choice that permits notification records to be retained.
 */
private const val ENGLISH_AUDIO_LIMIT =
    "Although Android grants broad notification visibility, Chronicle does not store notification content or notification metadata because " +
    "Notification Activity was not separately accepted."

private val ENGLISH_NOTIFICATION_ACCESS: CopyResolver = englishCopy(
    mapOf(
        R.string.nad_unavailable_title to "Access unavailable",
        R.string.nad_unavailable_affordance to "This access is not included in this release.",
        R.string.nad_unavailable_body to "This release does not request Android Notification access.",
        R.string.nad_audio_status to "Audio Status",
        R.string.nad_audio_metadata to "Audio Metadata",
        R.string.nad_notification_activity to "Notification Activity",
        R.string.nad_accepted_data_type to "An accepted study data type",
        R.string.nad_needs to "needs",
        R.string.nad_need to "need",
        R.string.nad_title_both to "Allow audio and notification access?",
        R.string.nad_title_audio to "Allow audio media-session access?",
        R.string.nad_title_notification to "Allow notification activity access?",
        R.string.nad_purpose_both to "Chronicle uses Android Notification access for media-session status and for the " +
            "notification activity you separately accepted.",
        R.string.nad_purpose_audio to "Chronicle uses Android Notification access to observe active media-session app, " +
            "playback status, and the media metadata covered by the audio data types you accepted.",
        R.string.nad_purpose_notification to "Chronicle uses Android Notification access to record the notification source app, " +
            "category, timing, and events covered by Notification Activity.",
        R.string.nad_limit_notification to "It does not collect notification text, sender names, or message content.",
        R.string.nad_limit_audio to ENGLISH_AUDIO_LIMIT,
        R.string.nad_affordance to "%s %s Android Notification access. Tap to review why and open settings.",
        R.string.nad_body to "%s %s Research records are encrypted on this device and uploaded " +
            "only to the enrolled study server for its authorized research team. Chronicle does not sell " +
            "or use this data for advertising. You can cancel now or revoke access later. Android will " +
            "show the system access screen next.",
    ),
)

internal fun notificationAccessDisclosure(
    activeModules: Collection<AndroidCollectionSource>,
    copy: CopyResolver = ENGLISH_NOTIFICATION_ACCESS,
): NotificationAccessDisclosure {
    fun s(id: Int, vararg args: Any) = copy(id, args)
    if (!BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS) {
        return NotificationAccessDisclosure(
            title = s(R.string.nad_unavailable_title),
            affordanceMessage = s(R.string.nad_unavailable_affordance),
            body = s(R.string.nad_unavailable_body),
        )
    }
    val audioLabels = buildList {
        if (AndroidCollectionSource.AUDIO_ACTIVITY in activeModules) add(s(R.string.nad_audio_status))
        if (AndroidCollectionSource.AUDIO_CONTENT in activeModules) add(s(R.string.nad_audio_metadata))
    }
    val notificationActivity = AndroidCollectionSource.NOTIFICATION_ACTIVITY in activeModules
    val names = (audioLabels + if (notificationActivity) listOf(s(R.string.nad_notification_activity)) else emptyList())
        .joinToString(", ")
        .ifBlank { s(R.string.nad_accepted_data_type) }
    val namedModuleCount = audioLabels.size + if (notificationActivity) 1 else 0
    val verb = s(if (namedModuleCount <= 1) R.string.nad_needs else R.string.nad_need)

    val title = s(
        when {
            audioLabels.isNotEmpty() && notificationActivity -> R.string.nad_title_both
            audioLabels.isNotEmpty() -> R.string.nad_title_audio
            else -> R.string.nad_title_notification
        },
    )
    val purpose = s(
        when {
            audioLabels.isNotEmpty() && notificationActivity -> R.string.nad_purpose_both
            audioLabels.isNotEmpty() -> R.string.nad_purpose_audio
            else -> R.string.nad_purpose_notification
        },
    )
    val notificationLimit = if (notificationActivity) {
        s(R.string.nad_limit_notification)
    } else {
        s(R.string.nad_limit_audio)
    }
    return NotificationAccessDisclosure(
        title = title,
        affordanceMessage = s(R.string.nad_affordance, names, verb),
        body = s(R.string.nad_body, purpose, notificationLimit),
    )
}

/**
 * Pure sensor-row presenter kept outside the Fragment so capability precedence is JVM-testable.
 * Hardware-absent modules are intentionally filtered before state reconciliation, which means
 * `state == null` even when a study enables them; availability must therefore be evaluated first.
 */
internal fun sensorCollectionStatusText(
    state: CollectionModuleState?,
    isAvailable: Boolean,
    capability: CollectionCapability?,
    resolve: (Int) -> String,
    stop: CollectionStopState = CollectionStopState(),
): String = collectionRowStatusText(state, isAvailable, capability, resolve, stop, R.string.ds_status_off_share)

internal fun collectionRowStatusText(
    state: CollectionModuleState?,
    isAvailable: Boolean,
    capability: CollectionCapability?,
    resolve: (Int) -> String,
    stop: CollectionStopState,
    offStatus: Int,
): String {
    if (state?.unavailable == true) return resolve(R.string.ds_status_device_unavailable)
    if (!isAvailable) return resolve(R.string.ds_sensor_unavailable)
    if (state?.serverEnabled != true) return resolve(R.string.ds_status_not_collected)
    val blocked = stop.participation?.let { resolve(it.copy.status) } ?: stop.requiredModuleMessage
        ?: capability?.takeUnless { it.canCollectNow }?.message
    if (state.accepted && blocked != null) return resolve(R.string.ds_status_allowed) + "\n" + blocked
    return resolve(when {
        state.requiredApplied && state.accepted -> R.string.ds_status_required_collecting
        state.requiredAndDeclined -> R.string.ds_status_declined_paused
        state.requiredApplied -> R.string.ds_status_required_accept
        state.accepted -> R.string.ds_status_on
        state.phase == CollectionModulePhase.DECLINED -> R.string.ds_status_off_declined
        capability != null && !capability.canCollectNow && !capability.canRequestAccess -> return capability.message
        else -> offStatus
    })
}

internal data class PendingModuleReview(val state: CollectionModuleState, val ownerKey: String) {
    fun toBundle() = Bundle().apply {
        putString(MODULE, state.moduleId.id)
        putBoolean(ENABLED, state.serverEnabled)
        putString(DECISION, state.decision.name)
        state.decidedAtEpochMillis?.let { putLong(DECIDED_AT, it) }
        putBoolean(REQUIRED, state.requiredApplied)
        putInt(VERSION, state.appliedVersion)
        putString(OWNER, ownerKey)
    }

    companion object {
        private const val MODULE = "module"
        private const val ENABLED = "enabled"
        private const val DECISION = "decision"
        private const val DECIDED_AT = "decided_at"
        private const val REQUIRED = "required"
        private const val VERSION = "version"
        private const val OWNER = "owner"

        fun fromBundle(saved: Bundle) = PendingModuleReview(
            CollectionModuleState(
                moduleId = requireNotNull(AndroidCollectionSource.fromIdOrNull(saved.getString(MODULE).orEmpty())),
                serverEnabled = saved.getBoolean(ENABLED),
                decision = ParticipantDecision.valueOf(requireNotNull(saved.getString(DECISION))),
                decidedAtEpochMillis = if (saved.containsKey(DECIDED_AT)) saved.getLong(DECIDED_AT) else null,
                requiredApplied = saved.getBoolean(REQUIRED),
                appliedVersion = saved.getInt(VERSION),
            ),
            requireNotNull(saved.getString(OWNER)),
        )
    }
}

internal data class CollectionStopState(
    val participation: ParticipationStop? = null,
    val requiredModuleMessage: String? = null,
)

internal data class ModuleReviewCompletion(val accepted: Boolean, val result: Result<Boolean>)

internal class ModuleDisclosureReview(private val savedState: SavedStateHandle) : ViewModel() {
    var permissionFollowUpPending: Boolean
        get() = savedState.get<Boolean>(PERMISSION_FOLLOW_UP_PENDING) ?: false
        set(value) { savedState[PERMISSION_FOLLOW_UP_PENDING] = value }
    var permissionRequestInFlight: Boolean
        get() = savedState.get<Boolean>(PERMISSION_REQUEST_IN_FLIGHT) ?: false
        set(value) { savedState[PERMISSION_REQUEST_IN_FLIGHT] = value }
    var pendingHealthConnectRequest: Boolean
        get() = savedState.get<Boolean>(PENDING_HEALTH_CONNECT) ?: false
        set(value) { savedState[PENDING_HEALTH_CONNECT] = value }
    var pending: PendingModuleReview?
        get() = savedState.get<Bundle>(PENDING)?.let { PendingModuleReview.fromBundle(it) }
        set(value) { savedState[PENDING] = value?.toBundle() }
    val completion = MutableLiveData<ModuleReviewCompletion?>()
    private var applying = false

    fun onResult(context: Context, resultCode: Int, data: Intent?) {
        val request = pending ?: return
        val reviewed = setOf(request.state.moduleId)
        val accepted = when {
            resultCode != Activity.RESULT_OK -> null
            CollectionOrientationActivity.acceptedFrom(data) == reviewed -> true
            CollectionOrientationActivity.declinedFrom(data) == reviewed -> false
            else -> null
        }
        if (accepted == null) {
            clear()
            return
        }
        savedState[ACCEPTED] = accepted
        resumePending(context)
    }

    fun resumePending(context: Context) {
        val request = pending ?: return
        val accepted = savedState.get<Boolean>(ACCEPTED) ?: return
        if (applying) return
        applying = true
        val appContext = context.applicationContext
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { participantStorageWrite {
                applyDecision(appContext, request, accepted)
            } }
            clear()
            applying = false
            completion.value = ModuleReviewCompletion(accepted, result)
        }
    }

    private fun applyDecision(context: Context, request: PendingModuleReview, accepted: Boolean): Boolean {
        val owner = ResearchPersistenceGate.captureOwner(context) ?: return false
        if (ResearchErasureFence.enrollmentKey(owner) != request.ownerKey) return false
        val coordinator = CollectionLoopCoordinator(context)
        val trigger = if (request.state.requiredApplied) ConsentTrigger.SETTINGS_CHANGE else ConsentTrigger.PARTICIPANT_TOGGLE
        if (accepted) return coordinator.applyReviewedModuleAcceptance(request.state, owner, trigger)
        coordinator.applyDecisions(accepted = emptySet(), declined = setOf(request.state.moduleId), trigger = trigger)
        return true
    }

    private fun clear() {
        pending = null
        savedState.remove<Boolean>(ACCEPTED)
    }

    private companion object {
        const val PERMISSION_FOLLOW_UP_PENDING = "permission_follow_up_pending"
        const val PERMISSION_REQUEST_IN_FLIGHT = "permission_request_in_flight"
        const val PENDING_HEALTH_CONNECT = "pending_health_connect"
        const val PENDING = "module_review_pending"
        const val ACCEPTED = "module_review_accepted"
    }
}

private fun Fragment.moduleRowLabel(row: LinearLayout, description: String): TextView =
    (row.getChildAt(0) as? TextView ?: TextView(requireContext())).apply {
        text = description
        setTextColor(resources.getColor(R.color.chronicle_text_primary, null))
        setTextAppearance(R.style.Chronicle_Body)
        minLines = 2
        includeFontPadding = true
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
    }

private fun Fragment.moduleRowSwitch(row: LinearLayout, description: String, enabled: Boolean, checked: Boolean): MaterialSwitch =
    (row.getChildAt(1) as? MaterialSwitch ?: MaterialSwitch(requireContext())).apply {
        setOnCheckedChangeListener(null)
        text = ""
        contentDescription = description
        minHeight = resources.getDimensionPixelSize(R.dimen.chronicle_touch_target)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { gravity = Gravity.CENTER_VERTICAL }
        isEnabled = enabled
        isChecked = checked
    }

private fun Fragment.sensorRecordingLine(sensor: AndroidSensorType, show: Boolean, sensors: SensorDashboardSummary): String {
    if (!show) return ""
    if (SensorTypeMapping.isPersistentSensor(sensor)) return "\n" + getString(R.string.ds_sensor_recorded_on_change)
    val rate = sensors.rateHzByType[sensor] ?: return ""
    val active = sensors.activeSecondsByType[sensor] ?: 0
    val period = sensors.periodSecondsByType[sensor] ?: 0
    val idle = (period - active).coerceAtLeast(0)
    return "\n" + getString(R.string.ds_sensor_study_setting, rate.toString(), active.toString(), idle.toString())
}

private fun collectionPauseReason(storagePaused: Boolean, modules: List<CollectionModuleState>): Int? = when {
    storagePaused -> R.string.ds_status_paused_storage
    modules.any { it.requiredAndDeclined } -> R.string.ds_status_paused_required
    else -> null
}

private fun reconcileRows(list: LinearLayout, rows: List<View>) {
    for (index in list.childCount - 1 downTo 0) {
        if (list.getChildAt(index) !in rows) list.removeViewAt(index)
    }
    rows.forEachIndexed { index, row ->
        if (list.getChildAt(index) !== row) {
            (row.parent as? ViewGroup)?.removeView(row)
            list.addView(row, index)
        }
    }
}

private fun computeCapabilities(
    context: Context,
    states: List<CollectionModuleState>,
    environment: CapabilityEnvironment,
): Map<AndroidCollectionSource, CollectionCapability> {
    // The one-time Play boundary deliberately removes restricted sensor-state rows. Resolve
    // the canonical sensor IDs as well as persisted state so their absence cannot be mistaken
    // for support and rendered as configurable controls in the minimal artifact.
    val ids = (states.map { it.moduleId } + SENSOR_SOURCES).distinct()
    return runCatching {
        CollectionCapabilityResolver.resolveAll(
            ids,
            environment,
            context.copyResolver(),
        )
    }.getOrElse {
        ids.associateWith {
            CollectionCapability.TemporaryFailure(
                context.getString(R.string.ds_capability_failed),
            )
        }
    }
}

private fun moduleNames(context: Context, states: List<CollectionModuleState>): String =
    states.joinToString(", ") { CollectionConsentCopy.label(context, it.moduleId) }

private fun newModuleRow(context: Context): LinearLayout = LinearLayout(context).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    val pad = resources.getDimensionPixelSize(R.dimen.eq_space_4)
    setPadding(pad, pad, pad, pad)
    minimumHeight = resources.getDimensionPixelSize(R.dimen.chronicle_sensor_row_min_height)
    setBackgroundResource(R.drawable.bg_panel)
    val topMargin = resources.getDimensionPixelSize(R.dimen.eq_space_2)
    layoutParams = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { setMargins(0, topMargin, 0, 0) }
}
