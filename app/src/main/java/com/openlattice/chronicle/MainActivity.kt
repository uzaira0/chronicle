package com.openlattice.chronicle

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.RequiresApi
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.openlattice.chronicle.services.notifications.hasNotificationListenerAccess
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.openlattice.chronicle.collection.state.CollectionAckRetryQueue
import com.openlattice.chronicle.collection.state.CollectionLoopCoordinator
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.services.lifecycle.DeviceStateSampler
import com.openlattice.chronicle.services.notifications.DeviceUnlockMonitoringService
import com.openlattice.chronicle.services.notifications.hasPostNotificationsRuntimePermission
import com.openlattice.chronicle.services.sync.triggerImmediateChronicleSync
import com.openlattice.chronicle.services.withdrawal.ParticipantWithdrawalManager
import com.openlattice.chronicle.services.withdrawal.WithdrawalState
import com.openlattice.chronicle.services.withdrawal.WithdrawalStateStore
import com.openlattice.chronicle.ui.OverviewFragment
import com.openlattice.chronicle.collection.capability.activeModuleAccessMissing
import com.openlattice.chronicle.ui.DataSharingFragment
import com.openlattice.chronicle.ui.SettingsHomeFragment
import com.openlattice.chronicle.ui.UploadsFragment
import com.openlattice.chronicle.ui.CollectionAccessDisclosureDialog
import com.openlattice.chronicle.ui.openStoreRecovery
import com.openlattice.chronicle.ui.storageFailureHandler
import com.openlattice.chronicle.storage.LocalStoreRecoveryRequiredException
import com.openlattice.chronicle.storage.LocalStoreState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val FOREGROUND_SYNC_INTERVAL = 60_000L
private val STARTUP_DIALOG_TAGS =
    listOf("batteryExemption", "hibernationExemption", "backgroundDataRestricted", "oemBackgroundGuidance",
        NotificationRationaleDialog.TAG, CollectionAccessDisclosureDialog.TAG)

class MainActivity(private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO) : AppCompatActivity() {

    private lateinit var enrollmentSettings: EnrollmentSettings
    private lateinit var bottomNav: BottomNavigationView

    private var routingJob: Job? = null
    private var enrolledServicesStarted = false
    private var ackRouteAttempted = false
    /** Missing Android access is asked once per app open: kept across a rotation, not across a new launch. */
    private var accessRouteAttempted = false
    /** Read with the startup route, off-main: an accepted, active module lacks its Android access. */
    private var startupAccessMissing = false
    private var lastForegroundSyncEnqueuedAt: Long? = null

    // Optional, one-time notification ask (Android 13+). Notifications are NOT required to
    // collect data — this is the single place the app asks, on first dashboard land after a
    // consent-first enrollment. The result is never gated; collection runs either way. Allow → [onNotificationsAllowed].
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> askNextAfterNotifications(); if (granted) onNotificationsAllowed() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        accessRouteAttempted = savedInstanceState?.getBoolean(STATE_ACCESS_ROUTE_ATTEMPTED) ?: false
        setContentView(R.layout.activity_main)

        lifecycleScope.launch(storageFailureHandler()) {
            enrollmentSettings = withContext(ioDispatcher) { EnrollmentSettings(applicationContext) }
            WithdrawalStateStore(this@MainActivity).states.observe(this@MainActivity) { state ->
                if (state == WithdrawalState.COMPLETE || state == WithdrawalState.CANCELLED) routeFromLocalEnrollment()
            }
            routeFromLocalEnrollment()
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    startActivity(Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_HOME)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    })
                }
            })
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ACCESS_ROUTE_ATTEMPTED, accessRouteAttempted)
    }

    /** Creation, resume and completed withdrawal share the authoritative off-main Room read. */
    private fun routeFromLocalEnrollment() {
        if (!::enrollmentSettings.isInitialized || isFinishing) return
        routingJob?.cancel()
        routingJob = lifecycleScope.launch(storageFailureHandler()) {
            val (enrolled, accessMissing) = try {
                withContext(ioDispatcher) {
                    // Unreadable retained acknowledgments need the recovery screen, like an unreadable store.
                    CollectionAckRetryQueue.of(applicationContext).load()
                    // Refresh the cached identity fields as well as Room after withdrawal.
                    val enrolled = EnrollmentSettings(applicationContext).hasConfiguredEnrollmentOrThrow()
                    // Read here so the startup questions can ask for it in order, before the background prompts.
                    enrolled to (enrolled && try {
                        activeModuleAccessMissing(applicationContext)
                    } catch (e: Exception) {
                        Log.w("MainActivity", "Failed to read module access status", e)
                        false
                    })
                }
            } catch (error: LocalStoreRecoveryRequiredException) {
                // A full disk keeps the appropriate participant screen reachable; the next resume retries the read.
                ResearchPersistenceGate.closeForPersistenceFailure()
                val identity = if (LocalStoreState.of(error) == LocalStoreState.WriteRefused) {
                    withContext(ioDispatcher) { EnrollmentSettings(applicationContext).hasEnrollmentIdentity() }
                } else false
                navigateWhenStarted {
                    if (openStoreRecovery(error)) finish()
                    else {
                        if (!routeToEnrollmentOrWithdrawal(identity) && !::bottomNav.isInitialized) {
                            setupNavigation()
                            handleSelectTabExtra(intent)
                        }
                    }
                }
                return@launch
            } catch (error: CancellationException) {
                throw error
            } catch (error: RuntimeException) {
                Log.e("MainActivity", "Enrollment read failed", error)
                false to false
            }
            navigateWhenStarted { applyStartupRoute(enrolled, accessMissing) }
        }
    }

    /** Runs inside [navigateWhenStarted]: the route the startup read decided. */
    private fun applyStartupRoute(enrolled: Boolean, accessMissing: Boolean) {
        if (routeToEnrollmentOrWithdrawal(enrolled)) return
        startupAccessMissing = accessMissing
        // Navigation may already exist without the services: a withdrawal or a full disk set it up first.
        if (!enrolledServicesStarted) {
            enrolledServicesStarted = true
            startEnrolledServices()
        }
        if (!::bottomNav.isInitialized) {
            setupNavigation()
            handleSelectTabExtra(intent)
        }
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            showNextExemptionDialog()
            resumeEnrolled()
        }
    }

    private fun routeToEnrollmentOrWithdrawal(enrolled: Boolean): Boolean {
        val withdrawal = WithdrawalStateStore(this).state()
        if (withdrawal.requiresResolution) {
            ParticipantWithdrawalManager.resumePending(this)
            if (!::bottomNav.isInitialized) {
                setupNavigation()
                selectTab(R.id.nav_settings)
            }
            return true
        }
        if (!enrolled) {
            DeviceUnlockMonitoringService.stopService(applicationContext)
            startActivity(Intent(this, Enrollment::class.java).apply {
                data = intent.data
                action = intent.action
            })
            finish()
            return true
        }
        return false
    }

    /**
     * The one boundary for navigation an asynchronous read decides. Its job survives STOPPED, so the result waits for
     * STARTED: a fragment transaction after onSaveInstanceState would crash (H-STALE-NAV, AND-V01). ast-grep rule
     * android-main-activity-async-navigation keeps every such tab change inside it.
     */
    private suspend fun navigateWhenStarted(route: () -> Unit) = lifecycle.withStarted { if (!isFinishing) route() }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleSelectTabExtra(intent)
    }

    /** Honors a deep-link (e.g. the collection-review notification) asking to open a given tab. */
    private fun handleSelectTabExtra(intent: Intent?) {
        val tab = intent?.getIntExtra(EXTRA_SELECT_TAB, 0) ?: 0
        if (tab != 0) selectTab(tab)
    }

    private fun setupNavigation() {
        bottomNav = findViewById(R.id.mainBottomNav)
        bottomNav.setOnItemSelectedListener { item ->
            val fragment = when (item.itemId) {
                R.id.nav_uploads -> UploadsFragment()
                R.id.nav_data_sharing -> DataSharingFragment()
                R.id.nav_settings -> SettingsHomeFragment()
                else -> OverviewFragment()
            }
            showFragment(fragment)
            true
        }
        // Not keyed on savedInstanceState: a recreation can arrive before any tab was committed.
        if (supportFragmentManager.findFragmentById(R.id.mainFragmentContainer) == null) {
            bottomNav.selectedItemId = R.id.nav_overview
        }
    }

    private fun showFragment(fragment: Fragment) {
        if (supportFragmentManager.findFragmentById(R.id.mainFragmentContainer)?.javaClass == fragment.javaClass) return
        supportFragmentManager
            .beginTransaction()
            .replace(R.id.mainFragmentContainer, fragment)
            .commitNow()
    }

    /** Switches the bottom nav to [itemId] (used by in-page links, e.g. the Overview review card). */
    fun selectTab(itemId: Int) {
        if (::bottomNav.isInitialized) bottomNav.selectedItemId = itemId
    }

    private fun startEnrolledServices() {
        lifecycleScope.launch(storageFailureHandler()) {
            withContext(ioDispatcher) {
                // Notification permission is NOT a gate: collection runs whether or not notifications are granted; a denial
                // only hides reminders and alerts. The optional ask is the dashboard's first dialog (showNextExemptionDialog).
                DeviceStateSampler.record(applicationContext)
                EnrolledWork.reconcile(applicationContext)
                CollectionLoopCoordinator(applicationContext).collectorRuntime.updateSensorService()
                DeviceUnlockMonitoringService.reconcile(applicationContext)
            }
        }.invokeOnCompletion { if (it != null) enrolledServicesStarted = false }
    }

    /**
     * True when Chronicle is exempt from app hibernation / permission auto-reset
     * ("Pause app activity if unused"). Fails open — if the platform query throws,
     * we skip the prompt rather than nag on a state we can't read.
     *
     * An enabled notification listener also counts: Android auto-exempts such apps
     * from hibernation and greys out the "Manage app if unused" toggle, but
     * isAutoRevokeWhitelisted still reports false for them — without this check the
     * dialog re-prompts forever on a device where the participant can't act on it.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun isExemptFromAppHibernation(): Boolean =
        runCatching {
            packageManager.isAutoRevokeWhitelisted ||
                hasNotificationListenerAccess(this)
        }.getOrDefault(true)

    /** Background data off, or Data Saver on without an exemption. Fails open, like the check above. */
    private val backgroundDataRestricted: Boolean
        get() = runCatching {
            val connectivity = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivity.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        }.getOrDefault(false)

    override fun onResume() {
        super.onResume()
        routeFromLocalEnrollment()
    }

    /**
     * Shows the next startup dialog after the routing read confirms enrollment: the one-time notification
     * question first, then missing Android access for an accepted module (once per app open, on Data Sharing),
     * then the background-collection prompts. Every resume rechecks local enrollment.
     */
    private fun showNextExemptionDialog() {
        if (!::enrollmentSettings.isInitialized) return
        // A permission prompt or settings page pauses and resumes this activity; without the tag check each return
        // stacked another copy of a dialog that was still open. One dialog at a time (shown now, so a second call in
        // the same frame sees it); the next one shows after this one is answered.
        if (startupDialogOpen || maybeAskNotificationsOnce()) return
        if (accessStepDue) {
            onCollectionAccessRequested()
            selectTab(R.id.nav_data_sharing)
            // Data Sharing owns the request flow and its Usage Access disclosure; its answer asks the next question.
            currentDataSharing?.access?.requestMissingAccessAtStartup()
            return
        }
        if (!hasIgnoreBatteryOptimization(this) &&
            enrollmentSettings.isBatteryOptimizationDialogEnabled()
        ) {
            BatteryOptimizationExemptionDialog().showNow(supportFragmentManager, "batteryExemption")
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            !isExemptFromAppHibernation() &&
            enrollmentSettings.isHibernationExemptionDialogEnabled()
        ) {
            // App hibernation force-stops Chronicle and auto-revokes its permissions after
            // months without UI opens — the normal state for a passive collection device.
            // One dialog at a time: this chains behind the battery prompt.
            AppHibernationExemptionDialog().showNow(supportFragmentManager, "hibernationExemption")
        } else if (backgroundDataRestricted && enrollmentSettings.isBackgroundDataDialogEnabled()) {
            BackgroundDataRestrictionDialog().showNow(supportFragmentManager, "backgroundDataRestricted")
        } else if (OemBackgroundGuidance.matches(Build.MANUFACTURER) &&
            enrollmentSettings.isOemGuidanceDialogEnabled()
        ) {
            OemBackgroundGuidanceDialog().showNow(supportFragmentManager, "oemBackgroundGuidance")
        }
    }

    private val currentDataSharing: DataSharingFragment?
        get() = supportFragmentManager.findFragmentById(R.id.mainFragmentContainer) as? DataSharingFragment

    internal fun onCollectionAccessRequested() {
        accessRouteAttempted = true
    }

    /** Missing Android access was found and not yet asked for in this app open. */
    private val accessStepDue: Boolean
        get() = startupAccessMissing && !accessRouteAttempted

    /** A tagged startup dialog, or Data Sharing's startup access request, is waiting for its answer. */
    private val startupDialogOpen: Boolean
        get() = STARTUP_DIALOG_TAGS.any { supportFragmentManager.findFragmentByTag(it) != null } ||
            currentDataSharing?.access?.startupAccessRequestOpen == true

    private fun resumeEnrolled() {
        promoteServicesIfNotificationsNowAllowed()
        maybeTriggerForegroundSync()
        routeToAcknowledgmentIfPending()
    }

    /**
     * Asks for notification permission once, ever (Android 13+), the first time an enrolled
     * participant lands on the dashboard. This is the app's single, optional notification ask —
     * it replaces the old enrollment-gating "OPEN SETTINGS" screen. Denying it does not affect
     * data collection; it suppresses study reminders, "a new data option needs your review"
     * alerts, and the optional Identify User device-unlock prompt. Settings provides an explicit
     * request/system-settings recovery path if Identify User is enabled later. A persisted flag
     * keeps this general dashboard prompt to a single ask across resumes / process death. It comes first; the
     * background-access dialogs follow once it is answered ([askNextAfterNotifications]). True when it asked.
     */
    private fun maybeAskNotificationsOnce(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        if (hasPostNotificationsRuntimePermission(this)) return false
        val prefs = getSharedPreferences("main_activity_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("notification_asked", false)) return false
        prefs.edit().putBoolean("notification_asked", true).apply()
        return true.also { NotificationRationaleDialog().showNow(supportFragmentManager, NotificationRationaleDialog.TAG) }
    }

    /** Called by [NotificationRationaleDialog] once the participant has read why notifications are asked. */
    internal fun requestNotificationPermission() {
        notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun maybeTriggerForegroundSync() {
        val now = SystemClock.elapsedRealtime()
        if (lastForegroundSyncEnqueuedAt?.let { now - it < FOREGROUND_SYNC_INTERVAL } == true) return
        lastForegroundSyncEnqueuedAt = now
        triggerImmediateChronicleSync(applicationContext)
    }

    private fun routeToAcknowledgmentIfPending() {
        if (ackRouteAttempted) return
        lifecycleScope.launch {
            val pending = withContext(ioDispatcher) {
                try {
                    CollectionLoopCoordinator(applicationContext).pendingAcknowledgmentSnapshot()
                } catch (e: Exception) {
                    Log.e("MainActivity", "Pending acknowledgment status is unavailable")
                    null
                }
            }
            if (pending == null) {
                Toast.makeText(this@MainActivity, R.string.ds_capability_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            val decisionPending = pending.modules.isNotEmpty()
            navigateWhenStarted {
                if (decisionPending && !ackRouteAttempted) {
                    ackRouteAttempted = true
                    // A module is awaiting a per-module decision — land the participant on the Data
                    // Sharing tab to review it. No bulk "I agree": each module is decided individually
                    // there (the old all-at-once acknowledgment screen is retired).
                    selectTab(R.id.nav_data_sharing)
                }
            }
        }
    }

    /**
     * Android 13+ keeps the ongoing notification of a foreground service promoted while notifications were not allowed
     * out of the shade after they are allowed. Enrollment starts the services before the notification ask, so when the
     * participant allows notifications (here, or from Settings' Identify device user request) the enrolled services
     * are started again; each start promotes its service again, which posts its notification.
     */
    internal fun onNotificationsAllowed() {
        notificationsAllowedAtLastCheck = true
        if (enrolledServicesStarted) startEnrolledServices()
    }

    /** POST_NOTIFICATIONS as last seen by [promoteServicesIfNotificationsNowAllowed]; null before the first enrolled resume. */
    private var notificationsAllowedAtLastCheck: Boolean? = null

    /**
     * A grant made outside Chronicle (Android Settings > Apps > Chronicle > Notifications) reaches no permission
     * callback; the enrolled resume sees it instead. Only a change from not allowed to allowed restarts the services,
     * so ordinary resumes start nothing, and a grant Chronicle's own dialog already handled is not handled twice.
     */
    private fun promoteServicesIfNotificationsNowAllowed() {
        val allowed = hasPostNotificationsRuntimePermission(this)
        if (allowed && notificationsAllowedAtLastCheck == false) onNotificationsAllowed()
        notificationsAllowedAtLastCheck = allowed
    }

    /**
     * A startup question was answered: the notification question (Android's dialog returned, or it was dismissed) or
     * Data Sharing's missing-access request. Continue with the next one. Posted so the question's own removal runs
     * first; a later resume asks instead when the activity is not in front.
     */
    internal fun askNextAfterNotifications() {
        window.decorView.post {
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !supportFragmentManager.isStateSaved) {
                showNextExemptionDialog()
            }
        }
    }

    companion object {
        /** Intent extra: a bottom-nav item id to switch to on launch (e.g. from a notification). */
        const val EXTRA_SELECT_TAB = "extra_select_tab"
        private const val STATE_ACCESS_ROUTE_ATTEMPTED = "access_route_attempted"
    }
}
