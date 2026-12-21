package com.openlattice.chronicle.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.MainActivity
import com.openlattice.chronicle.R
import com.openlattice.chronicle.collection.DistributionActivityHealth
import com.openlattice.chronicle.collection.DistributionSpecialAccess
import com.openlattice.chronicle.collection.HealthConnectRecordType
import com.openlattice.chronicle.collection.state.CollectionConsentCopy
import com.openlattice.chronicle.collection.capability.PermissionStatus
import com.openlattice.chronicle.collection.device.HealthConnectScopeStore
import com.openlattice.chronicle.collection.permissions.PermissionKind
import com.openlattice.chronicle.collection.state.CollectionLoopCoordinator
import com.openlattice.chronicle.utils.DeviceSettingsNavigator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class DataSharingAccessRequests(
    private val fragment: Fragment,
    private val review: () -> ModuleDisclosureReview,
    private val startRefresh: () -> Unit,
) {
    private val moduleReview get() = review()
    private val affordanceRows = mutableMapOf<Pair<String, String>, View>()
    var permissionStatus = PermissionStatus(emptyList(), needHealthConnect = false)

    fun clearViews() = affordanceRows.clear()

    fun restore(savedState: Bundle?) {
        startupAccessRequestPending = savedState?.getBoolean(STARTUP_ACCESS_PENDING) ?: startupAccessRequestPending
    }

    fun save(outState: Bundle) {
        outState.putBoolean(STARTUP_ACCESS_PENDING, startupAccessRequestPending)
    }

    fun onModulesRead() {
        if (startupAccessRequestPending) runStartupAccessRequest()
    }

    private var startupAccessRequestPending = false

    /** A pending access flow, disclosure or native permission request blocks the next startup question. */
    val startupAccessRequestOpen: Boolean
        get() = startupAccessRequestPending || moduleReview.permissionRequestInFlight || moduleReview.permissionFollowUpPending ||
            fragment.parentFragmentManager.findFragmentByTag(CollectionAccessDisclosureDialog.TAG) != null

    fun requestMissingAccessAtStartup() {
        startupAccessRequestPending = true
    }

    // Runtime (dangerous) permission request — e.g. ACTIVITY_RECOGNITION, needed by the
    // android_activity_recognition / android_sleep_segments sources and the step-counter / significant-motion sensors. The
    // result is not gated; the refresh loop re-reads grants and updates the affordance. If a Health
    // Connect grant is also pending, it is launched once this resolves (system shows one screen at a time).
    private val runtimePermissionLauncher = fragment.registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { onCollectionPermissionResult() }

    // Health Connect grant flow (android_health_connect module). NOT the normal runtime dialog — this opens
    // Health Connect's own permission screen. The Play compiler folds this branch away, so the
    // no-op flavor compatibility type is not retained in the minimized artifact.
    private val healthConnectPermissionLauncher: ActivityResultLauncher<Set<String>>? =
        if (BuildConfig.HAS_HEALTH_CONNECT) {
            fragment.registerForActivityResult(
                DistributionActivityHealth.healthPermissionContract(),
            ) { onCollectionPermissionResult() }
        } else {
            null
        }

    private fun onCollectionPermissionResult() {
        moduleReview.permissionRequestInFlight = false
        moduleReview.permissionFollowUpPending = true
        // A grant takes effect now: the sensor service re-arms a sensor that waited for it (the step counter).
        val appContext = fragment.requireContext().applicationContext
        fragment.lifecycleScope.launch(fragment.storageFailureHandler()) {
            withContext(Dispatchers.IO) { CollectionLoopCoordinator(appContext).collectorRuntime.updateSensorService() }
        }
        continuePermissionFollowUp()
    }

    fun continuePermissionFollowUp() {
        if (!fragment.isResumed || fragment.parentFragmentManager.isStateSaved || !moduleReview.permissionFollowUpPending) return
        moduleReview.permissionFollowUpPending = false
        startRefresh()
        if (BuildConfig.HAS_HEALTH_CONNECT && moduleReview.pendingHealthConnectRequest) {
            launchHealthConnect(continuesStartup = true)
        } else (fragment.activity as? MainActivity)?.askNextAfterNotifications()
    }

    /**
     * Adds a "Grant access" affordance for each kind of permission an ACTIVE module is still missing.
     * The runtime + Health Connect grants share one row (they chain through one tap); the two
     * Settings-based special accesses (notification listener, accessibility) get their own rows
     * because each deep-links to a different system Settings screen and returns no result.
     * No rows are added when every active module already holds its permission.
     */
    fun addPermissionAffordances(list: MutableList<View>) {
        if (permissionStatus.needUsageAccess) {
            val names = permissionStatus.usageAccessModules.map { CollectionConsentCopy.label(fragment.requireContext(), it) }
            val message = if (names.size == 1) fragment.getString(R.string.ds_usage_access_needed, names.single())
            else fragment.getString(R.string.ds_usage_access_multiple,
                fragment.getString(R.string.ds_join_names, names.dropLast(1).joinToString(", "), names.last()))
            list.add(
                affordanceRow(
                    message,
                    fragment.getString(R.string.ds_review_access),
                    fragment.getString(R.string.ds_review_access_cd),
                ) { confirmUsageAccessDisclosure() },
            )
        }
        if (permissionStatus.missingRuntime.isNotEmpty() || permissionStatus.needHealthConnect) {
            list.add(
                affordanceRow(
                    fragment.getString(R.string.ds_permissions_needed),
                    fragment.getString(if (permanentlyDeniedRuntime()) R.string.ds_open_app_settings else R.string.ds_grant_access),
                    fragment.getString(if (permanentlyDeniedRuntime()) R.string.ds_open_app_settings else R.string.ds_grant_access_cd),
                ) { requestMissingPermissions() },
            )
        }
        if (BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS && permissionStatus.needNotificationListener) {
            val disclosure = notificationAccessDisclosure(
                permissionStatus.notificationAccessModules, fragment.requireContext().copyResolver(),
            )
            list.add(
                affordanceRow(
                    disclosure.affordanceMessage,
                    fragment.getString(R.string.ds_open_settings),
                    fragment.getString(R.string.ds_open_notification_settings_cd),
                ) { openNotificationListenerSettings() },
            )
        }
        if (BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS && permissionStatus.needAccessibility) {
            list.add(
                affordanceRow(
                    fragment.getString(R.string.ds_accessibility_needed),
                    fragment.getString(R.string.ds_open_settings),
                    fragment.getString(R.string.ds_open_accessibility_cd),
                ) { DistributionSpecialAccess.showInteractionAccessibilityDisclosure(fragment) },
            )
        }
    }

    /** A panel with a message and one action button — the shape every permission affordance uses. */
    private fun affordanceRow(message: String, buttonText: String, buttonCd: String, onClick: () -> Unit): View {
        val key = message to buttonCd
        affordanceRows[key]?.let { return it }
        val row = LinearLayout(fragment.requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            val pad = resources.getDimensionPixelSize(R.dimen.eq_space_4)
            setPadding(pad, pad, pad, pad)
            setBackgroundResource(R.drawable.bg_panel)
            val topMargin = resources.getDimensionPixelSize(R.dimen.eq_space_2)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(0, topMargin, 0, topMargin) }
        }
        row.addView(
            TextView(fragment.requireContext()).apply {
                text = message
                setTextColor(resources.getColor(R.color.chronicle_text_primary, null))
                setTextAppearance(R.style.Chronicle_Body)
            },
        )
        row.addView(
            MaterialButton(fragment.requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = resources.getDimensionPixelSize(R.dimen.eq_space_2) }
                text = buttonText
                minHeight = resources.getDimensionPixelSize(R.dimen.chronicle_touch_target)
                contentDescription = buttonCd
                setOnClickListener { onClick() }
            },
        )
        affordanceRows[key] = row
        return row
    }

    /**
     * Requests the runtime / Health Connect permissions the active modules are still missing. The
     * system shows one permission UI at a time, so a Health Connect grant (if also needed) is
     * launched from the runtime request's callback; if only Health Connect is missing it launches
     * directly. The Settings-based special accesses are handled by their own affordance rows.
     */
    private fun permanentlyDeniedRuntime(status: PermissionStatus = permissionStatus): Boolean {
        val requested = fragment.requireContext().getSharedPreferences("runtime_permission_requests", Context.MODE_PRIVATE)
        return status.missingRuntime.any {
            requested.getBoolean(it, false) && !fragment.shouldShowRequestPermissionRationale(it)
        }
    }

    /**
     * The existing request flow, started by the startup order. Android's permission screens pause MainActivity, whose
     * resume asks the next question; a request with nothing to show, or a declined disclosure, asks it here.
     */
    private fun runStartupAccessRequest() {
        startupAccessRequestPending = false
        if (permissionStatus.hasMissing) requestMissingPermissions(continuesStartup = true)
        else (fragment.activity as? MainActivity)?.askNextAfterNotifications()
    }

    fun requestMissingPermissions(continuesStartup: Boolean = false, status: PermissionStatus = permissionStatus) {
        if (startupAccessRequestOpen) return
        (fragment.activity as? MainActivity)?.onCollectionAccessRequested()
        if (status.needUsageAccess) {
            confirmUsageAccessDisclosure(continuesStartup, status)
            return
        }
        val runtime = status.missingRuntime
        moduleReview.pendingHealthConnectRequest = status.needHealthConnect
        when {
            runtime.isNotEmpty() && permanentlyDeniedRuntime(status) -> {
                val opened = DeviceSettingsNavigator.open(
                    fragment.requireContext(), Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.parse("package:${fragment.requireContext().packageName}")),
                )
                if (!opened && continuesStartup) (fragment.activity as? MainActivity)?.askNextAfterNotifications()
            }
            runtime.isNotEmpty() -> {
                check(fragment.requireContext().getSharedPreferences("runtime_permission_requests", Context.MODE_PRIVATE)
                    .edit().apply { runtime.forEach { putBoolean(it, true) } }.commit())
                moduleReview.permissionRequestInFlight = true
                runtimePermissionLauncher.launch(runtime.toTypedArray())
            }
            moduleReview.pendingHealthConnectRequest -> launchHealthConnect(continuesStartup)
            status.needNotificationListener -> openNotificationListenerSettings(continuesStartup)
            status.needAccessibility ->
                DistributionSpecialAccess.showInteractionAccessibilityDisclosure(fragment, continuesStartup)
            else -> if (continuesStartup) (fragment.activity as? MainActivity)?.askNextAfterNotifications()
        }
    }

    private fun confirmUsageAccessDisclosure(continuesStartup: Boolean = false, status: PermissionStatus = permissionStatus) =
        CollectionAccessDisclosureDialog.show(fragment, PermissionKind.USAGE_ACCESS, continuesStartup,
            usageModules = status.usageAccessModules)

    private fun launchHealthConnect(continuesStartup: Boolean = false) {
        moduleReview.pendingHealthConnectRequest = false
        if (!BuildConfig.HAS_HEALTH_CONNECT) return
        val configured = runCatching {
            HealthConnectScopeStore.of(fragment.requireContext()).read()
        }.getOrElse {
            Log.e(TAG, "Health Connect scope is unavailable")
            Toast.makeText(fragment.requireContext(), R.string.ds_hc_scope_unavailable, Toast.LENGTH_LONG).show()
            if (continuesStartup) (fragment.activity as? MainActivity)?.askNextAfterNotifications()
            return
        }
        if (configured.isEmpty()) {
            Toast.makeText(
                fragment.requireContext(),
                fragment.getString(R.string.ds_hc_none_configured),
                Toast.LENGTH_LONG,
            ).show()
            if (continuesStartup) (fragment.activity as? MainActivity)?.askNextAfterNotifications()
            return
        }
        CollectionAccessDisclosureDialog.show(fragment, PermissionKind.HEALTH_CONNECT, continuesStartup, healthTypes = configured)
    }

    fun openHealthConnectAccess(configured: Set<HealthConnectRecordType>): Boolean {
        val launcher = healthConnectPermissionLauncher ?: return false
        // The permission request stays bound to the record types the participant just reviewed.
        return runCatching {
            moduleReview.permissionRequestInFlight = true
            launcher.launch(DistributionActivityHealth.healthPermissionsToRequest(fragment.requireContext(), configured))
            true
        }.onFailure { error ->
            moduleReview.permissionRequestInFlight = false
            Log.w(TAG, "Unable to open Health Connect permission screen", error)
            Toast.makeText(fragment.requireContext(), R.string.ds_hc_open_failed, Toast.LENGTH_LONG).show()
        }.getOrDefault(false)
    }

    private fun openNotificationListenerSettings(continuesStartup: Boolean = false) {
        if (!BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS) return
        CollectionAccessDisclosureDialog.show(fragment, PermissionKind.NOTIFICATION_LISTENER, continuesStartup,
            notificationModules = permissionStatus.notificationAccessModules)
    }

    private companion object {
        const val TAG = "DataSharingFragment"
        const val STARTUP_ACCESS_PENDING = "startup_access_pending"
    }
}
