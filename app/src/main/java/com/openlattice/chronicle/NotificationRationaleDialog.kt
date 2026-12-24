package com.openlattice.chronicle

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import androidx.annotation.StringRes
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.state.CollectionModuleState
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.ui.DashboardDataRepository
import com.openlattice.chronicle.ui.storageFailureHandler
import com.openlattice.chronicle.ui.studyRemindersEnabled
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@StringRes
internal fun notificationRationaleBody(reminders: Boolean, modules: List<CollectionModuleState>, shared: Boolean): Int {
    val identification = shared && modules.any { it.serverEnabled && it.moduleId == AndroidCollectionSource.USER_IDENTIFICATION }
    return when {
        reminders && identification -> R.string.notification_rationale_body_both
        reminders -> R.string.notification_rationale_body_reminders
        identification -> R.string.notification_rationale_body_identification
        else -> R.string.notification_rationale_body
    }
}

/**
 * Says what notifications are for before Android's one-time notification permission dialog. It is the first startup
 * dialog: "Not now" (or back) lets the background-access dialogs follow; Continue hands over to Android's dialog,
 * whose answer does the same ([MainActivity.askNextAfterNotifications]).
 */
class NotificationRationaleDialog : DialogFragment() {
    private var permissionRequested = false

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        MaterialAlertDialogBuilder(requireActivity())
            .setTitle(R.string.notification_rationale_title)
            .setMessage(R.string.notification_rationale_body)
            .setPositiveButton(R.string.continue_action) { _, _ ->
                permissionRequested = true
                (activity as? MainActivity)?.requestNotificationPermission()
            }
            .setNegativeButton(R.string.notification_rationale_not_now, null)
            .create().also { prompt ->
                val app = requireContext().applicationContext
                lifecycleScope.launch(storageFailureHandler()) {
                    val body = withContext(Dispatchers.IO) {
                        notificationRationaleBody(studyRemindersEnabled(app), DashboardDataRepository.collectionModules(app),
                            EnrollmentSettings(app).getSharedDevice() == true)
                    }
                    if (dialog === prompt) prompt.setMessage(getString(body))
                }
            }

    /** Not called when the dialog is only torn down for a configuration change (DialogFragment drops its listener). */
    override fun onDismiss(dialog: DialogInterface) {
        super.onDismiss(dialog)
        if (!permissionRequested) (activity as? MainActivity)?.askNextAfterNotifications()
    }

    companion object {
        const val TAG = "notificationRationale"
    }
}
