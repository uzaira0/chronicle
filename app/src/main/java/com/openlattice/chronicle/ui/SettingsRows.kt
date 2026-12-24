package com.openlattice.chronicle.ui

import android.view.View
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.materialswitch.MaterialSwitch
import com.openlattice.chronicle.R
import com.openlattice.chronicle.services.upload.DeviceSharingReporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun View.bindSettingsRows() {
    fun row(id: Int, title: Int, icon: Int, secondary: Int = View.NO_ID) =
        findViewById<ActionRow>(id).apply { bind(title, icon, secondary) }
    fun ActionRow.attach(id: Int) {
        val toggle = findViewById<MaterialSwitch>(id)
        removeView(toggle)
        attachSwitch(toggle)
    }
    row(R.id.identifyUserSwitchRow, R.string.settings_identify_device_user, R.drawable.symbol_person,
        R.id.identifyUserStatus).apply {
        attach(R.id.identifyUserSwitch)
        detail.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    row(R.id.notificationAccessSwitchRow, R.string.notification_access, R.drawable.symbol_notifications)
        .attach(R.id.notificationAccessSwitch)
    row(R.id.phoneSharedSwitchRow, R.string.settings_phone_shared, R.drawable.symbol_person).apply {
        attach(R.id.phoneSharedSwitch)
        detail.setText(R.string.settings_phone_shared_explanation)
        detail.visibility = View.VISIBLE
    }
    row(R.id.batterySettingsButton, R.string.battery_optimization_header, R.drawable.symbol_battery_full)
    row(R.id.oemSettingsButton, R.string.settings_oem_access_unverified, R.drawable.symbol_schedule)
    row(R.id.surveyNotificationSettingsButton, R.string.settings_survey_notifications, R.drawable.symbol_notifications,
        R.id.surveyNotificationStatus)
    row(R.id.identifyUserNotificationSettingsButton, R.string.settings_open_notification_settings, R.drawable.symbol_notifications)
    row(R.id.reminderTimingButton, R.string.reminder_timing_title, R.drawable.symbol_schedule)
    row(R.id.studyPrivacyPolicyButton, R.string.settings_active_privacy_policy, R.drawable.symbol_description,
        R.id.studyPolicyEffectiveAt)
    row(R.id.studyWithdrawalSettingsButton, R.string.study_withdrawal_options, R.drawable.symbol_description)
    row(R.id.privacyPolicyButton, R.string.platform_policy_title, R.drawable.symbol_description)
    row(R.id.openSourceLicensesButton, R.string.settings_open_source_licenses, R.drawable.symbol_description)
}

/** Announce a new value only after it is durable. Leaving Settings must not cancel a pending local save. */
internal fun MaterialSwitch.bindSharingSwitch(
    host: FragmentActivity,
    saved: Boolean,
    owner: String?,
    saving: (Job) -> Unit,
    onSaved: () -> Unit,
) {
    setOnCheckedChangeListener(null)
    isChecked = saved
    setOnCheckedChangeListener { toggle, requested ->
        if (!toggle.isEnabled) return@setOnCheckedChangeListener
        toggle.isEnabled = false
        toggle.isChecked = !requested
        host.lifecycleScope.launch(host.storageFailureHandler()) {
            val app = host.applicationContext
            try {
                withContext(Dispatchers.IO) { DeviceSharingReporter.save(app, requested, owner) }
                toggle.isChecked = requested
            } finally {
                toggle.isEnabled = true
            }
            host.sendSharingAnswer()
            onSaved()
        }.also(saving)
    }
}

private fun FragmentActivity.sendSharingAnswer() = lifecycleScope.launch(storageFailureHandler()) {
    withContext(Dispatchers.IO) { DeviceSharingReporter.sendFromSettings(applicationContext) }
}

internal fun View.showIdentityRow(shown: Boolean, attention: Boolean) {
    val state = if (shown) View.VISIBLE else View.GONE
    findViewById<View>(R.id.deviceUserHeading).visibility = state
    findViewById<View>(R.id.settingsIdentificationPanel).visibility = state
    findViewById<ActionRow>(R.id.identifyUserSwitchRow).apply {
        visibility = state
        leading(R.drawable.symbol_person, if (attention) Tone.ATTENTION else Tone.NORMAL)
    }
}
