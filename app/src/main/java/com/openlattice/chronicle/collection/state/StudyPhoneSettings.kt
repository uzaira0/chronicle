package com.openlattice.chronicle.collection.state

import android.content.Context
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.storage.checkLocalStoreWrite

/**
 * The study's phone-wide collection settings, kept from the last applied [AndroidCollectionSettings] (the enrollment
 * manifest's, then each settings revision's): the Original Chronicle switch, which routes every usage-log type to App
 * Usage with no service class or standby bucket, and the silence-form length in hours (null: no silence form).
 */
internal object StudyPhoneSettings {
    private const val PREFS = "chronicle_study_phone_settings"
    private const val ORIGINAL_CHRONICLE = "original_chronicle"
    private const val SILENT_AFTER_HOURS = "silent_after_hours"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun save(context: Context, settings: AndroidCollectionSettings): Boolean = prefs(context).edit()
        .putBoolean(ORIGINAL_CHRONICLE, settings.originalChronicle)
        .apply { settings.silentAfterHours?.let { putInt(SILENT_AFTER_HOURS, it) } ?: remove(SILENT_AFTER_HOURS) }
        .commit()

    fun originalChronicle(context: Context): Boolean = prefs(context).getBoolean(ORIGINAL_CHRONICLE, false)

    fun silentAfterHours(context: Context): Int? =
        prefs(context).takeIf { it.contains(SILENT_AFTER_HOURS) }?.getInt(SILENT_AFTER_HOURS, 0)?.takeIf { it > 0 }

    /** The enrollment ended: nothing of its study's settings stays. */
    fun clear(context: Context) = checkLocalStoreWrite(prefs(context).edit().clear().commit())
}
