package com.openlattice.chronicle.utils

import android.content.Context
import com.openlattice.chronicle.R
import com.openlattice.chronicle.preferences.EncryptedPrefsHelper
import com.openlattice.chronicle.services.upload.LAST_UPDATED_SETTING
import com.openlattice.chronicle.services.upload.LATEST_TIMESTAMP_UPLOADED_SETTING
import java.time.OffsetDateTime
import java.time.ZoneOffset

internal object UploadTimes {
    fun updateUploadInfo(context: Context, latestTimestampUploaded: OffsetDateTime?) {
        val settings = EncryptedPrefsHelper.getEncryptedPrefs(context)
        with(settings.edit()) {
            putString(LAST_UPDATED_SETTING, OffsetDateTime.now(ZoneOffset.UTC).toString())
            if (latestTimestampUploaded != null) {
                putString(LATEST_TIMESTAMP_UPLOADED_SETTING, latestTimestampUploaded.toString())
            }
            apply()
        }
    }

    fun getLastUpload(context: Context): String = uploadTime(context, LAST_UPDATED_SETTING)

    fun getLatestTimestampUploaded(context: Context): String = uploadTime(context, LATEST_TIMESTAMP_UPLOADED_SETTING)

    private fun uploadTime(context: Context, key: String): String =
        EncryptedPrefsHelper.getEncryptedPrefs(context).getString(key, null)?.let(Utils::formatAsMediumDateTime)
            ?: context.getString(R.string.upload_never)
}
