package com.openlattice.chronicle.ui

import android.view.View
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.openlattice.chronicle.MainActivity
import com.openlattice.chronicle.R
import com.openlattice.chronicle.collection.capability.CollectionCapabilityResolver
import com.openlattice.chronicle.collection.capability.activeModulePermissionStatus
import com.openlattice.chronicle.utils.Utils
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
            refreshDashboardCard({ DashboardDataRepository.enrollment(app) }) { enrollment ->
                view.findViewById<TextView>(R.id.overviewStudyId).text = enrollment?.let {
                    getString(R.string.overview_study, it.studyId?.toString() ?: getString(R.string.overview_no_study))
                } ?: getString(R.string.dashboard_study_unavailable)
                view.findViewById<TextView>(R.id.overviewParticipantId).text = enrollment?.let {
                    getString(it.stop?.copy?.participant ?: R.string.overview_participant, it.participantId)
                }.orEmpty()
            }
            refreshDashboardCard({
                DashboardDataRepository.lastUpload(app) to Utils.getLatestTimestampUploaded(app)
            }) { times ->
                view.findViewById<TextView>(R.id.overviewLastUpload).text =
                    times?.first ?: getString(R.string.dashboard_upload_summary_unavailable)
                view.findViewById<TextView>(R.id.overviewLatestTimestamp).text =
                    times?.let { getString(R.string.overview_latest_timestamp, it.second) }.orEmpty()
            }
            refreshDashboardCard({
                val stop = DashboardDataRepository.enrollment(app).stop
                val modules = DashboardDataRepository.collectionModules(app)
                DashboardDataRepository.collectionSummary(app, modules, stop) to
                    (stop == null && activeModulePermissionStatus(modules, environment).hasMissing)
            }) { collection ->
                bindCollection(view, collection?.first, collection?.second == true)
            }
            refreshDashboardCard({ DashboardDataRepository.serverHealth(app) }) { health ->
                view.findViewById<TextView>(R.id.overviewServerHealth).text = health?.let {
                    getString(R.string.overview_server_health, it.message)
                } ?: getString(R.string.dashboard_server_unavailable)
            }
        }
    }

    override fun onPause() {
        refreshJob?.cancel()
        refreshJob = null
        super.onPause()
    }

    private fun bindCollection(view: View, collection: CollectionStatusSummary?, accessNeeded: Boolean) {
        val collectionStatus = view.findViewById<TextView>(R.id.overviewCollectionStatus)
        if (collection != null && (collection.waitingReview > 0 || accessNeeded)) {
            // A module is awaiting a decision, or an accepted module still lacks its OS access
            // (so it counts as active but collects nothing). Make the card a persistent shortcut
            // into the Data Sharing tab, where the participant reviews each module and its access.
            collectionStatus.text = getString(
                if (collection.waitingReview > 0) {
                    R.string.overview_collection_status_review
                } else {
                    R.string.overview_collection_status_access
                },
                collection.message,
            )
            collectionStatus.isClickable = true
            collectionStatus.isFocusable = true
            collectionStatus.setOnClickListener {
                (activity as? MainActivity)?.selectTab(R.id.nav_data_sharing)
            }
        } else {
            collectionStatus.text = collection?.let { getString(R.string.overview_collection_status, it.message) }
                ?: getString(R.string.collection_status_unavailable)
            collectionStatus.setOnClickListener(null)
            collectionStatus.isClickable = false
            collectionStatus.isFocusable = false
        }
    }
}
