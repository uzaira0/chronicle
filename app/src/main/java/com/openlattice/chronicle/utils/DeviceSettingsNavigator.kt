package com.openlattice.chronicle.utils

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import com.openlattice.chronicle.OemBackgroundGuidance

/** Resolves device Settings intents, then tries Chronicle's App info before general Settings. */
public object DeviceSettingsNavigator {
    private const val TAG = "DeviceSettingsNav"

    /**
     * Whether a screen on this device handles [intent]. `Intent.resolveActivity` returns an explicit intent's own
     * component without asking the package manager, so a vendor screen missing from this device would pass it.
     */
    public fun canOpen(context: Context, intent: Intent): Boolean = runCatching {
        context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null
    }.getOrDefault(false)

    public fun resolvedIntent(context: Context, preferred: Intent): Intent =
        taskFlagged(context, candidates(context, listOf(preferred)).firstOrNull { canOpen(context, it) }
            ?: Intent(Settings.ACTION_SETTINGS))

    public fun open(context: Context, preferred: Intent): Boolean = open(context, listOf(preferred))

    /** Opens the first of [preferred] this device has and lets start, in order; general Settings when none does. */
    public fun open(context: Context, preferred: List<Intent>): Boolean =
        candidates(context, preferred).any { canOpen(context, it) && launch(context, taskFlagged(context, it)) } ||
            launch(context, taskFlagged(context, Intent(Settings.ACTION_SETTINGS)))

    private fun candidates(context: Context, preferred: List<Intent>): List<Intent> =
        preferred + OemBackgroundGuidance.preferredIntents("", context.packageName, "").filterNot { fallback ->
            preferred.any { it.filterEquals(fallback) }
        }

    private fun taskFlagged(context: Context, intent: Intent): Intent =
        if (context is Activity) intent else intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun launch(context: Context, intent: Intent): Boolean = runCatching {
        context.startActivity(intent)
        true
    }.onFailure {
        Log.w(TAG, "Unable to open device settings (${it.javaClass.simpleName})")
    }.getOrDefault(false)
}
