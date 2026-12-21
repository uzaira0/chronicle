package com.openlattice.chronicle

import android.content.Context
import android.text.TextUtils
import androidx.lifecycle.lifecycleScope
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.capability.activePermissionModules
import com.openlattice.chronicle.collection.state.CollectionLoopStore
import com.openlattice.chronicle.collection.state.StudyPhoneSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.openlattice.chronicle.utils.UsageAccess

internal fun Context.usageAccessMessage(modules: Collection<AndroidCollectionSource>): CharSequence {
    val (intro, details) = usageParagraphs(modules)
    return TextUtils.concat(intro, "\n\n", details, "\n\n", getText(R.string.usage_access_next))
}

private fun Context.usageParagraphs(modules: Collection<AndroidCollectionSource>): Pair<CharSequence, String> {
    val apps = AndroidCollectionSource.USAGE_EVENTS in modules
    val data = usageAccessSources(modules, apps)
    val details = if (data.isEmpty() || (apps && data.size == 1)) getString(R.string.usage_access_disclosure_body)
    else getString(R.string.usage_access_details, android.icu.text.ListFormatter.getInstance(resources.configuration.locales[0]).format(data))
    return getText(if (apps) R.string.usage_settings_permission else R.string.usage_access_other) to details
}

private fun Context.usageAccessSources(modules: Collection<AndroidCollectionSource>, apps: Boolean): List<String> {
    // Original Chronicle records these usage-log events under App Usage without the separate modules.
    val originalUsage = apps && StudyPhoneSettings.originalChronicle(this)
    return buildList {
        if (apps) add(getString(R.string.usage_access_apps))
        if (AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS in modules) add(getString(R.string.usage_access_screens))
        // The usage-log rows of System Events (15-18, 26-29), Settings History (5) and Notifications (10, 12).
        if (originalUsage || AndroidCollectionSource.DEVICE_LIFECYCLE in modules)
            add(getString(R.string.usage_access_system_events))
        if (AndroidCollectionSource.APP_NETWORK_USAGE in modules) add(getString(R.string.usage_access_network))
        if (originalUsage || AndroidCollectionSource.DEVICE_SETTINGS in modules)
            add(getString(R.string.usage_access_settings))
        if (originalUsage || AndroidCollectionSource.NOTIFICATIONS in modules)
            add(getString(R.string.usage_access_notifications))
    }
}

class PermissionActivity : AppCompatActivity() {

    private lateinit var openSettingsBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_permission)
        if (hasUsageSettingPermission(this)) {
            doMainActivity(this, intent)
            finish()
        }

        openSettingsBtn = findViewById(R.id.open_settings_btn)
        openSettingsBtn.isEnabled = false
        lifecycleScope.launch {
            val active = withContext(Dispatchers.IO) {
                activePermissionModules(CollectionLoopStore.of(applicationContext).loadAll().values)
            }
            val (intro, details) = usageParagraphs(active)
            findViewById<TextView>(R.id.permissionsText).text = intro
            findViewById<TextView>(R.id.accessDetails).text = details
            openSettingsBtn.isEnabled = true
        }
        openSettingsBtn.setOnClickListener{
            handleGetUsageAccessSettings()
        }
    }

    private fun handleGetUsageAccessSettings() {
        getUsageAccessSettings()
    }

    private fun getUsageAccessSettings() {
        val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
        if (intent.resolveActivity(packageManager) != null) {
            startActivity(intent)
        } else {
            val permissionsText = findViewById<TextView>(R.id.permissionsText)
            findViewById<android.view.View>(R.id.accessDetails).visibility = android.view.View.GONE
            findViewById<android.view.View>(R.id.usageInstruction).visibility = android.view.View.GONE
            permissionsText.text = getString(R.string.manual_usage_settings_permission)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing && hasUsageSettingPermission(this)) {
            doMainActivity(this, intent)
            finish()
        }
    }
}

fun doMainActivity(context: Context, intent: Intent) {
    val newActivityIntent = Intent(context, MainActivity::class.java).apply {
        action = intent.action
        data = intent.data
        flags = Intent.FLAG_ACTIVITY_NEW_TASK
    }

    context.startActivity(newActivityIntent)
}

fun hasUsageSettingPermission(context: Context): Boolean {
    return UsageAccess.isGranted(context)
}


fun hasIgnoreBatteryOptimization(context: Context): Boolean {
    // PowerManager answers for this app's own package, so no NameNotFoundException can arise here.
    val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    return powerManager.isIgnoringBatteryOptimizations(context.packageName)
}
