package com.openlattice.chronicle


import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.openlattice.chronicle.databinding.ActivityServerEnrollmentBinding
import com.openlattice.chronicle.services.withdrawal.ParticipantWithdrawalManager
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LocalStoreRecoveryRequiredException
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.ui.dailyFigures
import com.openlattice.chronicle.ui.section
import com.openlattice.chronicle.ui.toUploadDay
import com.openlattice.chronicle.ui.visibleUploadKinds
import com.openlattice.chronicle.ui.openStoreRecovery
import com.openlattice.chronicle.ui.readDashboardCard
import com.openlattice.chronicle.ui.DashboardDataRepository
import com.openlattice.chronicle.utils.recoverLocalFailure
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.FormatStyle
import java.util.Locale
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class ServerEnrollmentActivity : AppCompatActivity() {
    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var binding: ActivityServerEnrollmentBinding

    private fun postIfCurrent(action: () -> Unit) {
        runOnUiThread { if (!isFinishing && !isDestroyed) action() }
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }

    private fun readServer(id: Long): UploadServerEntity? =
        ChronicleDb.getInstance(applicationContext).uploadServerDao().getById(id)

    private fun showServerUnavailable() {
        binding.serverStatusMessage.setText(R.string.server_load_failed)
        binding.serverStatusMessage.visibility = View.VISIBLE
    }

    private fun <T> readLocal(
        read: () -> T,
        showFailure: () -> Unit = ::showServerUnavailable,
        render: (T) -> Unit,
    ) {
        lifecycleScope.launch {
            readDashboardCard({
                recoverLocalFailure({ Result.success(read()) }) { error ->
                    if (error is CancellationException) throw error
                    Result.failure(error)
                }
            }) { result ->
                if (isFinishing || isDestroyed) return@readDashboardCard
                if (result == null) {
                    showFailure()
                } else {
                    result.fold(render) { error ->
                        Log.e(TAG, "Server storage unavailable", error)
                        if (error is LocalStoreRecoveryRequiredException) {
                            if (openStoreRecovery(error)) finish()
                        } else {
                            showFailure()
                        }
                    }
                }
            }
        }
    }

    private var editServerId: Long = -1

    companion object {
        private const val TAG = "ServerEnrollment"
        const val EXTRA_SERVER_ID = "server_id"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        editServerId = intent.getLongExtra(EXTRA_SERVER_ID, -1)
        if (editServerId <= 0) {
            Toast.makeText(
                this,
                getString(R.string.server_enroll_invitation_required),
                Toast.LENGTH_LONG,
            ).show()
            finish()
            return
        }
        binding = ActivityServerEnrollmentBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        title = getString(R.string.title_server_settings)
        binding.serverDeleteButton.visibility = View.VISIBLE
        loadServer(editServerId)
        loadStats(editServerId)
        binding.serverDeleteButton.setOnClickListener { doDelete() }
    }

    private fun loadServer(id: Long) {
        readLocal({ readServer(id) }) { server ->
            if (server != null) {
                binding.serverFacts.card().apply {
                    fact(getString(R.string.server_name_hint), server.name, id = R.id.serverNameText)
                    fact(getString(R.string.server_url_hint), server.url, mono = true, id = R.id.serverUrlText)
                    fact(getString(R.string.server_study_id_hint), server.studyId, mono = true, id = R.id.serverStudyIdText)
                    fact(getString(R.string.server_participant_id_hint), server.participantId, id = R.id.serverParticipantIdText)
                }
            }
        }
    }

    private fun loadStats(serverId: Long) {
        binding.statsContainer.section(getString(R.string.server_upload_history))
        fun message(text: Int) {
            binding.statsText.bringToFront()
            binding.statsText.setText(text)
            binding.statsText.visibility = View.VISIBLE
            binding.statsContainer.visibility = View.VISIBLE
        }
        readLocal(
            read = {
                val stats = ChronicleDb.getInstance(applicationContext).uploadStatsDao().getRecentStats(serverId, 7)
                stats.map { it.toUploadDay() } to DashboardDataRepository.studyUploadKinds(applicationContext)
            },
            showFailure = { message(R.string.server_upload_history_failed) },
        ) { (days, enabled) ->
            var shown = false
            for (day in days) {
                val kinds = visibleUploadKinds(enabled, null, day.counts, emptyList())
                val date = uploadStatDay(day.date, resources.configuration.locales[0])
                if (binding.statsContainer.dailyFigures(date, day.counts, kinds)) shown = true
            }
            if (shown) binding.statsContainer.visibility = View.VISIBLE
            else message(R.string.server_no_uploads_recorded)
        }
    }

    /**
     * Deleting the enrolled server is a withdrawal: collection stops at once, the credential and
     * local data stay until the server acknowledges deletion, and the withdrawal worker erases local
     * data only after that. Without an API key the server can never be asked to delete, so nothing
     * changes and the participant is sent to the study team.
     */
    private fun doDelete() {
        if (editServerId <= 0) return

        readLocal({ readServer(editServerId) }) { server ->
            when {
                server == null -> finish()
                server.apiKey.isNullOrBlank() -> Toast.makeText(
                    this, getString(R.string.server_delete_needs_support), Toast.LENGTH_LONG,
                ).show()
                else -> MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.server_delete_confirm_title)
                    .setMessage(R.string.server_delete_confirm_message)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.server_delete_confirm_action) { _, _ -> beginWithdrawal() }
                    .show()
            }
        }
    }

    private fun beginWithdrawal() {
        binding.serverDeleteButton.isEnabled = false
        executor.execute {
            val started = ParticipantWithdrawalManager.begin(applicationContext)
            postIfCurrent {
                if (started) {
                    finish()
                } else {
                    binding.serverDeleteButton.isEnabled = true
                    Toast.makeText(this, getString(R.string.server_delete_failed), Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

/** The phone locale's medium date, day first in Spanish ("29-10-2026" in es-CL), "Oct 29, 2026" in English. */
internal fun uploadStatDay(day: String, locale: Locale): String = try {
    uploadStatDay(LocalDate.parse(day), locale)
} catch (_: DateTimeParseException) {
    day
}

internal fun uploadStatDay(date: LocalDate, locale: Locale = Locale.getDefault()): String =
    date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))
