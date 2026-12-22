package com.openlattice.chronicle.ui

import android.content.Context
import android.view.View
import android.widget.TextView
import com.openlattice.chronicle.storage.ChronicleDb
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.MainActivity
import com.openlattice.chronicle.R
import com.openlattice.chronicle.collection.capability.CollectionCapabilityResolver
import com.openlattice.chronicle.collection.capability.activeModulePermissionStatus
import com.openlattice.chronicle.utils.ExternalLinks
import com.openlattice.chronicle.utils.UploadTimes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class OverviewFragment : Fragment(R.layout.fragment_overview) {
    private var refreshJob: Job? = null

    override fun onResume() {
        super.onResume()
        val view = requireView()
        val app = requireContext().applicationContext
        val environment by lazy(LazyThreadSafetyMode.NONE) { CollectionCapabilityResolver.snapshot(app) }
        refreshJob = viewLifecycleOwner.lifecycleScope.launch(storageFailureHandler()) {
            refreshIdentity(view, app)
            val card = view.findViewById<Panel>(R.id.overviewUploadCard)
            // Time and health reads complete independently, in either order.
            val uploads = card.column().apply { line() }
            val healthRow = card.column()
            card.removeAllViews()
            card.stack(uploads)
            card.stack(healthRow)
            refreshDashboardCard({
                DashboardDataRepository.lastUpload(app) to UploadTimes.getLatestTimestampUploaded(app)
            }) { times ->
                uploads.removeAllViews()
                uploads.factRow(R.drawable.symbol_upload, R.string.last_upload_header,
                    times?.first ?: getString(R.string.dashboard_upload_summary_unavailable), R.id.overviewLastUpload)
                if (times != null) uploads.factRow(R.drawable.symbol_schedule, R.string.overview_latest_timestamp,
                    times.second, R.id.overviewLatestTimestamp)
            }
            refreshDashboardCard({
                val stop = DashboardDataRepository.enrollment(app).stop
                val modules = DashboardDataRepository.collectionModules(app)
                DashboardDataRepository.collectionSummary(app, modules, stop) to
                    (stop == null && activeModulePermissionStatus(modules, environment).hasMissing)
            }) { collection ->
                view.findViewById<Panel>(R.id.overviewCollectionCard).status(collection?.first, collection?.second == true) {
                    (activity as? MainActivity)?.selectTab(R.id.nav_data_sharing)
                }
            }
            // A copy of the app that Google Play did not install learns of a newer build from its own study server.
            refreshDashboardCard({ hostedUpdate(app) }) { update ->
                view.findViewById<Panel>(R.id.overviewUpdateCard).apply {
                    removeAllViews()
                    isVisible = update != null
                    if (update != null) stack(ActionRow(context).apply {
                        id = R.id.overviewUpdateRow
                        bind(R.string.overview_update_title, R.drawable.symbol_sync, R.id.overviewUpdateDetail)
                        detail.text = getString(R.string.overview_update_detail, update.build, BuildConfig.VERSION_CODE)
                        detail.isVisible = true
                        setOnClickListener { ExternalLinks.openHttps(context, update.page) }
                    })
                }
            }
            refreshDashboardCard({ DashboardDataRepository.serverHealth(app) }, watchServer = true) { health ->
                val message = health?.message ?: getString(R.string.dashboard_server_unavailable)
                healthRow.removeAllViews()
                healthRow.factRow(R.drawable.symbol_dns, R.string.overview_server_health, message, R.id.overviewServerHealth,
                    health = if (message == getString(R.string.server_health_healthy)) Tone.OK else Tone.ATTENTION)
            }
        }
    }

    private fun CoroutineScope.refreshIdentity(view: View, app: Context) {
        refreshDashboardCard({
            DashboardDataRepository.enrollment(app) to ChronicleDb.getInstance(app).uploadServerDao().getConfiguredServer()?.name
        }) { result ->
            val enrollment = result?.first
            view.findViewById<TextView>(R.id.overviewStudyName).text = result?.second.orEmpty()
            view.findViewById<TextView>(R.id.overviewNote).text = enrollment?.let {
                getString(it.stop?.copy?.participant ?: R.string.overview_participant)
            }.orEmpty()
            view.findViewById<Panel>(R.id.overviewIdentityCard).apply {
                removeAllViews()
                factRow(R.drawable.symbol_science, R.string.overview_study, enrollment?.let {
                    it.studyId?.toString() ?: getString(R.string.overview_no_study)
                } ?: getString(R.string.dashboard_study_unavailable), R.id.overviewStudyId, mono = true)
                if (enrollment != null) factRow(R.drawable.symbol_person, R.string.participant_label,
                    enrollment.participantId, R.id.overviewParticipantId)
            }
        }
    }

    override fun onPause() {
        refreshJob?.cancel()
        refreshJob = null
        super.onPause()
    }
}
