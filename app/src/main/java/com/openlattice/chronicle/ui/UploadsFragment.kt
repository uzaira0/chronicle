package com.openlattice.chronicle.ui

import com.openlattice.chronicle.uploadStatDay
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.openlattice.chronicle.services.upload.PendingUploadCounts
import com.openlattice.chronicle.services.upload.UploadTodaySummary
import com.openlattice.chronicle.R
import com.openlattice.chronicle.WorkSchedulingStatus
import com.openlattice.chronicle.collection.AndroidCaptureHoldReason
import com.openlattice.chronicle.collection.state.AMBIGUOUS_CAPTURE_CLOCK
import com.openlattice.chronicle.collection.capability.CollectionCapabilityResolver
import com.openlattice.chronicle.collection.capability.activeModulePermissionStatus
import com.openlattice.chronicle.services.sync.triggerImmediateChronicleSync
import com.openlattice.chronicle.services.upload.CUTOFF_UNRESOLVED
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadIssueBucket
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.services.upload.PendingUploadCounter
import com.openlattice.chronicle.services.upload.ServerRelease
import com.openlattice.chronicle.services.upload.ServerUpdateNote
import com.openlattice.chronicle.services.upload.missingAccessFamilies
import com.openlattice.chronicle.services.upload.uploadNowWhileHeld
import com.openlattice.chronicle.services.upload.requiredAccessFamilies
import com.openlattice.chronicle.services.upload.UploadDestinationIssue
import com.openlattice.chronicle.services.upload.UploadFailureIssue
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.utils.Utils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class UploadsFragment : Fragment(R.layout.fragment_uploads) {
    private var refreshJob: Job? = null
    // Set while the study server is older than this app: a run would send nothing, so Upload Now asks the server again
    // instead, and the sentence above it is why rows wait.
    private var heldBecauseServerIsOlder: String? = null
    // Set for five seconds after a tap so a second tap does not queue a second run.
    private var restingAfterTap = false
    // Set while Upload Now's question to the server is in flight.
    private var checkingServer = false

    private fun bindUploadNow(button: View) {
        button.isEnabled = !restingAfterTap && !checkingServer
        ViewCompat.setStateDescription(button, heldBecauseServerIsOlder)
    }

    /** Upload Now while held: one status step; if the server now names a release this build works with, the run starts. */
    private fun checkServer(button: View) {
        val appContext = requireContext().applicationContext
        checkingServer = true
        bindUploadNow(button)
        viewLifecycleOwner.lifecycleScope.launch(storageFailureHandler()) {
            val held = withContext(Dispatchers.IO) {
                runCatching { uploadNowWhileHeld(appContext) }
                    .onFailure { Log.w("UploadsFragment", "Server check failed", it) }
                    .getOrDefault(true)
            }
            checkingServer = false
            if (held) {
                bindUploadNow(button)
                return@launch
            }
            heldBecauseServerIsOlder = null
            context?.let { Toast.makeText(it, R.string.upload_queued, Toast.LENGTH_SHORT).show() }
            rest(button)
        }
    }

    private suspend fun rest(button: View) {
        restingAfterTap = true
        bindUploadNow(button)
        delay(5_000L)
        restingAfterTap = false
        bindUploadNow(button)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        // The rest's and the check's coroutines belong to the previous view and were cancelled with it.
        restingAfterTap = false
        checkingServer = false
        view.findViewById<ActionRow>(R.id.uploadsDetailsButton).details(view.findViewById(R.id.uploadsDetails))
        view.findViewById<MaterialButton>(R.id.uploadNowButton).setOnClickListener { button ->
            if (heldBecauseServerIsOlder != null) return@setOnClickListener checkServer(button)
            val appContext = requireContext().applicationContext
            restingAfterTap = true
            bindUploadNow(button)
            viewLifecycleOwner.lifecycleScope.launch(storageFailureHandler()) {
                val queued = withContext(Dispatchers.IO) {
                    runCatching { triggerImmediateChronicleSync(appContext).result.get() }
                        .onFailure { Log.w("UploadsFragment", "Upload enqueue failed", it) }
                        .isSuccess
                }
                context?.let {
                    Toast.makeText(it, if (queued) R.string.upload_queued else R.string.upload_queue_failed, Toast.LENGTH_SHORT).show()
                }
                rest(button)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val view = requireView()
        val app = requireContext().applicationContext
        val copy = app.copyResolver()
        val history = view.findViewById<LinearLayout>(R.id.uploadsHistory)
        val scheduling = history.column()
        val held = history.column()
        val servers = history.column()
        val serverUpdate = history.column()
        val local = history.column()
        history.removeAllViews()
        listOf(servers, serverUpdate, local, held, scheduling).forEach { history.stack(it) }
        var enabled = emptySet<Int>()
        var pending: PendingUploadCounts? = null
        var today: Pair<String, UploadTodaySummary>? = null
        var totals: List<UploadServerSummary>? = null
        fun render() {
            val kinds = visibleUploadKinds(enabled, pending, today?.second, totals.orEmpty())
            view.uploadSummary(today, kinds)
            view.findViewById<LinearLayout>(R.id.uploadsBreakdown).apply {
                pending?.let { pendingBreakdown(it, kinds) } ?: removeAllViews()
            }
            servers.removeAllViews()
            val result = totals
            when {
                result == null -> servers.uploadNotice(getString(R.string.dashboard_upload_history_unavailable))
                result.isEmpty() -> servers.uploadNotice(getString(R.string.uploads_none_configured))
                else -> result.forEach { servers.serverHistory(it, kinds) }
            }
        }
        refreshJob = viewLifecycleOwner.lifecycleScope.launch(storageFailureHandler()) {
            refreshDashboardCard({ DashboardDataRepository.studyUploadKinds(app) }) {
                enabled = it.orEmpty()
                render()
            }
            refreshDashboardCard({ DashboardDataRepository.servers(app) }) {
                scheduling.removeAllViews()
                if (WorkSchedulingStatus.unavailable) scheduling.uploadNotice(getString(R.string.work_scheduling_unavailable))
                totals = it
                render()
            }
            refreshDashboardCard({
                val db = ChronicleDb.getInstance(app)
                PendingUploadCounter.snapshot(db) to PendingUploadCounter.deletedAtStop(app, db)
            }) { snapshot ->
                view.findViewById<TextView>(R.id.uploadsRemaining).remaining(snapshot?.first?.total)
                view.findViewById<View>(R.id.uploadsRemainingLabel).isVisible = snapshot != null
                view.findViewById<TextView>(R.id.uploadsDeleted).apply {
                    val deleted = snapshot?.second ?: 0L
                    isVisible = deleted > 0
                    if (isVisible) text = getString(R.string.uploads_deleted_at_stop, deleted)
                }
                pending = snapshot?.first
                render()
            }
            refreshDashboardCard({
                DashboardDataRepository.lastUpload(app) to PendingUploadCounter.uploadedToday(app)
            }) { summary ->
                today = summary
                render()
            }

            refreshServerUpdate(view, serverUpdate, app, copy)
            refreshDetails(local, held, app, copy)
        }
    }

    private fun CoroutineScope.refreshServerUpdate(view: View, serverUpdate: LinearLayout, app: Context, copy: CopyResolver) {
        val readNote = { serverUpdateNote(app) }
        val bindNote = { note: ServerUpdateNote? ->
            // Under Remaining to Upload, in the Overview card's words; the server's own facts stay in Details.
            val sentence = note?.let { getString(serverHoldMessage(it)) }
            view.findViewById<TextView>(R.id.uploadsServerHold).apply {
                isVisible = sentence != null
                text = sentence.orEmpty()
            }
            heldBecauseServerIsOlder = if (note?.older == true) sentence else null
            bindUploadNow(view.findViewById(R.id.uploadNowButton))
            serverUpdate.removeAllViews()
            serverUpdate.uploadNotice(note?.let { renderServerUpdateNote(it, copy) }.orEmpty(), UploadNoticeTone.FACT)
        }
        refreshDashboardCard(readNote, bindNote)
        // A reply that names a new release, to any request, or a changed note is shown at once, not at the next refresh.
        launch { ServerRelease.changes.drop(1).collect { readDashboardCard(readNote, bindNote) } }
    }

    private fun CoroutineScope.refreshDetails(local: LinearLayout, held: LinearLayout, app: Context, copy: CopyResolver) {
        val environment by lazy(LazyThreadSafetyMode.NONE) { CollectionCapabilityResolver.snapshot(app) }
        refreshDashboardCard({
            val issues = uploadDiagnostics(app)
            if (issues.isNullOrEmpty()) issues?.let { "" } else {
                val modules = DashboardDataRepository.collectionModules(app)
                renderLocalUploadIssues(
                    issues, copy,
                    missingAccessFamilies(activeModulePermissionStatus(modules, environment)),
                    requiredAccessFamilies(modules, environment),
                    app.resources.configuration.locales[0],
                )
            }
        }) { issues ->
            local.removeAllViews()
            local.uploadNotice(issues ?: getString(R.string.upload_diagnostics_unavailable))
        }
        refreshDashboardCard({ PendingUploadCounter.heldCaptures(app) }) { counts ->
            held.removeAllViews()
            held.uploadNotice(when {
                counts == null -> getString(R.string.dashboard_held_uploads_unavailable)
                counts.isEmpty() -> ""
                else -> renderHeldCaptures(app, counts)
            })
        }
    }

    override fun onPause() {
        refreshJob?.cancel()
        refreshJob = null
        super.onPause()
    }
}

/**
 * What the study server named and answered while uploads wait for it, under the Server Health row, which already says
 * what that means for the participant. A line appears only when the server gave that fact.
 */
internal fun renderServerUpdateNote(note: ServerUpdateNote, copy: CopyResolver): String {
    fun s(id: Int, vararg args: Any) = copy(id, args)
    val lines = buildList {
        add(s(R.string.uploads_server_update_header))
        note.release?.let { add(s(R.string.uploads_server_update_release, it)) }
        if (note.older) add(s(R.string.uploads_server_update_floor, ServerRelease.FLOOR))
        val status = note.httpStatus
        val at = note.refusedAt?.let(Utils::formatAsMediumDateTime)
        if (status != null && at != null) {
            add(note.code?.let { s(R.string.uploads_server_update_answer, it, status, at) }
                ?: s(R.string.uploads_server_update_answer_status, status, at))
        }
        if (note.families.isNotEmpty()) {
            add(s(R.string.uploads_server_update_waiting, note.families.sorted().joinToString(", ") {
                s(LOCAL_UPLOAD_FAMILIES_BY_NAME[it].labelResource())
            }))
        }
    }
    // The header alone says nothing the Server Health row has not said.
    return if (lines.size > 1) lines.joinToString("\n") else ""
}

/**
 * [missingNow] is the access missing now, from the current PermissionStatus: an access-loss line says whether its
 * access is still missing or was granted since. An inactive module cannot establish a current grant.
 */
internal fun renderLocalUploadIssues(
    buckets: List<LocalUploadIssueBucket>,
    copy: CopyResolver,
    missingNow: Set<LocalUploadModuleFamily>,
    requiredNow: Set<LocalUploadModuleFamily>,
    locale: java.util.Locale = java.util.Locale.getDefault(),
): String {
    fun s(id: Int, vararg args: Any) = copy(id, args)
    if (buckets.isEmpty()) return ""
    val lines = buckets.joinToString("\n") { bucket ->
        val date = uploadStatDay(bucket.day, locale)
        val familyId = LOCAL_UPLOAD_FAMILIES_BY_NAME[bucket.moduleFamily]
        val family = s(familyId.labelResource())
        val issue = s(LOCAL_UPLOAD_ISSUES_BY_NAME[bucket.issue].labelResource())
        if (bucket.issue == LocalOperationalIssue.COLLECTION_ACCESS_MISSING.name) {
            val currentState = when (familyId) {
                in missingNow -> R.string.uploads_access_missing_now
                in requiredNow -> R.string.uploads_access_granted_now
                else -> R.string.uploads_access_not_requested_now
            }
            s(R.string.uploads_issue_access_line, date, family, issue, bucket.count,
                Utils.formatAsMediumDateTime(bucket.lastOccurredAt),
                s(currentState))
        } else {
            s(R.string.uploads_issue_line, date, family, issue, bucket.count)
        }
    }
    return s(R.string.uploads_issues_header, lines)
}

private val LOCAL_UPLOAD_FAMILIES_BY_NAME = LocalUploadModuleFamily.entries.associateBy { it.name }

private sealed interface LocalUploadIssueLabel {
    data class Destination(val issue: UploadDestinationIssue) : LocalUploadIssueLabel
    data class Operational(val issue: LocalOperationalIssue) : LocalUploadIssueLabel
    data class Failure(val issue: UploadFailureIssue) : LocalUploadIssueLabel
}

private val LOCAL_UPLOAD_ISSUES_BY_NAME = buildMap<String, LocalUploadIssueLabel> {
    UploadDestinationIssue.entries.forEach { put(it.name, LocalUploadIssueLabel.Destination(it)) }
    LocalOperationalIssue.entries.forEach { put(it.name, LocalUploadIssueLabel.Operational(it)) }
    AndroidCaptureHoldReason.entries.forEach { put(it.name, LocalUploadIssueLabel.Operational(LocalOperationalIssue.SAMPLE_QUARANTINED)) }
    UploadFailureIssue.entries.forEach { put(it.name, LocalUploadIssueLabel.Failure(it)) }
}

private fun LocalUploadModuleFamily?.labelResource(): Int = when (this) {
    LocalUploadModuleFamily.USAGE_LIFECYCLE -> R.string.kind_usage_family
    LocalUploadModuleFamily.BATTERY -> R.string.uploads_issue_family_battery
    LocalUploadModuleFamily.DEVICE_TELEMETRY -> R.string.uploads_issue_family_device
    LocalUploadModuleFamily.SENSOR -> R.string.uploads_issue_family_sensor
    LocalUploadModuleFamily.APP_RUNTIME -> R.string.uploads_issue_family_app_runtime
    LocalUploadModuleFamily.INTERACTION -> R.string.uploads_issue_family_interaction
    LocalUploadModuleFamily.AUDIO_ACTIVITY -> R.string.uploads_issue_family_audio_activity
    LocalUploadModuleFamily.AUDIO_CONTENT -> R.string.uploads_issue_family_audio_content
    LocalUploadModuleFamily.NOTIFICATION -> R.string.uploads_issue_family_notification
    LocalUploadModuleFamily.SLEEP -> R.string.uploads_issue_family_sleep
    LocalUploadModuleFamily.ACTIVITY_RECOGNITION -> R.string.uploads_issue_family_activity_recognition
    LocalUploadModuleFamily.HEALTH -> R.string.uploads_issue_family_health
    LocalUploadModuleFamily.CONNECTIVITY -> R.string.uploads_issue_family_connectivity
    LocalUploadModuleFamily.APP_NETWORK -> R.string.uploads_issue_family_app_network
    LocalUploadModuleFamily.DEVICE_SETTINGS -> R.string.uploads_issue_family_device_settings
    LocalUploadModuleFamily.LOCAL_STORE -> R.string.uploads_issue_family_local_store
    LocalUploadModuleFamily.SHARED_DEVICE_USE -> R.string.kind_shared_device_use
    null -> R.string.uploads_issue_family_unknown
}

private fun LocalUploadIssueLabel?.labelResource(): Int = when (this) {
    is LocalUploadIssueLabel.Destination -> when (issue) {
        UploadDestinationIssue.DESTINATION_MISSING -> R.string.uploads_issue_destination_missing
        UploadDestinationIssue.DESTINATION_IDENTITY_MISMATCH -> R.string.uploads_issue_identity_mismatch
        UploadDestinationIssue.DESTINATION_SOURCE_DEVICE_MISSING -> R.string.uploads_issue_source_device_missing
        UploadDestinationIssue.DESTINATION_SETUP_INCOMPLETE -> R.string.uploads_issue_setup_incomplete
        UploadDestinationIssue.DESTINATION_DISABLED -> R.string.uploads_issue_disabled
        UploadDestinationIssue.DESTINATION_NONCANONICAL -> R.string.uploads_issue_noncanonical
        UploadDestinationIssue.DESTINATION_CREDENTIAL_INCOMPLETE -> R.string.uploads_issue_credential_incomplete
    }
    is LocalUploadIssueLabel.Operational -> when (issue) {
        LocalOperationalIssue.APP_CRASH -> R.string.uploads_issue_app_crash
        LocalOperationalIssue.APP_CRASH_NATIVE -> R.string.uploads_issue_app_crash_native
        LocalOperationalIssue.APP_ANR -> R.string.uploads_issue_app_anr
        LocalOperationalIssue.SAMPLE_QUARANTINED -> R.string.uploads_issue_sample_quarantined
        LocalOperationalIssue.LOCAL_BUFFER_OVERFLOW -> R.string.uploads_issue_local_buffer_overflow
        LocalOperationalIssue.LOCAL_REQUEUE_OVERFLOW -> R.string.uploads_issue_local_requeue_overflow
        LocalOperationalIssue.LOCAL_WRITE_FAILED -> R.string.uploads_issue_local_write_failed
        LocalOperationalIssue.LOCAL_SHUTDOWN_DROPPED -> R.string.uploads_issue_local_shutdown_dropped
        LocalOperationalIssue.COLLECTION_GATE_DROPPED -> R.string.uploads_issue_collection_gate_dropped
        LocalOperationalIssue.MODULE_POLICY_ERASED -> R.string.uploads_issue_module_policy_erased
        LocalOperationalIssue.DIRECT_BOOT_CAPACITY_DROPPED -> R.string.uploads_issue_direct_boot_capacity_dropped
        LocalOperationalIssue.DIRECT_BOOT_CORRUPT_RECORD -> R.string.uploads_issue_direct_boot_corrupt_record
        LocalOperationalIssue.COLLECTION_PAUSED_STORAGE -> R.string.uploads_issue_collection_paused_storage
        LocalOperationalIssue.COLLECTION_ACCESS_MISSING -> R.string.uploads_issue_collection_access_missing
        LocalOperationalIssue.USAGE_HISTORY_EXPIRED -> R.string.uploads_issue_usage_history_expired
        // LocalUploadDiagnosticsStore.recent() never returns these; they are records, not problems.
        LocalOperationalIssue.PROCESS_EXIT, LocalOperationalIssue.CHRONICLE_UPDATED, LocalOperationalIssue.USAGE_LOG_READ,
        LocalOperationalIssue.CHRONICLE_STANDBY_BUCKET, LocalOperationalIssue.CHRONICLE_BACKGROUND_RESTRICTION,
        LocalOperationalIssue.SHARED_DEVICE_PROMPT -> R.string.uploads_issue_unknown
    }
    is LocalUploadIssueLabel.Failure -> when (issue) {
        UploadFailureIssue.HTTP_SERVER_ERROR -> R.string.uploads_issue_http_server_error
        UploadFailureIssue.HTTP_CLIENT_ERROR -> R.string.uploads_issue_http_client_error
        UploadFailureIssue.TIMEOUT -> R.string.uploads_issue_timeout
        UploadFailureIssue.DNS_FAILURE -> R.string.uploads_issue_dns_failure
        UploadFailureIssue.TLS_FAILURE -> R.string.uploads_issue_tls_failure
        UploadFailureIssue.CONNECTION_FAILURE -> R.string.uploads_issue_connection_failure
        UploadFailureIssue.UPLOAD_FAILURE -> R.string.uploads_issue_upload_failure
    }
    null -> R.string.uploads_issue_unknown
}

internal fun renderHeldCaptures(context: Context, counts: Map<String, Int>): String = context.getString(
    R.string.uploads_held_captures,
    counts[AndroidCaptureHoldReason.ORIGINAL_AUTHORIZATION_MISSING.name] ?: 0,
    counts[AMBIGUOUS_CAPTURE_CLOCK] ?: 0,
    counts[AndroidCaptureHoldReason.SERVER_REFUSED_CAPTURE.name] ?: 0,
    counts[CUTOFF_UNRESOLVED] ?: 0,
)
