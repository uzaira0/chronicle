package com.openlattice.chronicle.services.upload

import android.content.Context
import com.openlattice.chronicle.collection.state.QueueCaptureWindows
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.collection.state.releaseRefusedRows
import com.openlattice.chronicle.preferences.EncryptedPrefsHelper
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.checkLocalStoreWrite
import com.openlattice.chronicle.utils.Utils
import java.util.concurrent.ConcurrentHashMap

/**
 * The study server's release as it names itself in [HEADER] on its responses. A row the server refused by name (a 400
 * `UPLOAD_ROW_REJECTED` listing it in `rejectedRows`) stays in quarantine with the server's reason; when the status poll
 * finds a release this enrollment has not seen, those rows go back to their queues once, since the new server may accept
 * them. A server that names no release leaves them where they are.
 */
internal object ServerRelease {
    const val HEADER = "X-Chronicle-Server-Release"
    private const val MAX_LENGTH = 64
    private const val PREFS = "chronicle_server_release"
    private const val OWNER = "server_release_enrollment"
    private const val RELEASE = "server_release_name"
    private val seen = ConcurrentHashMap<String, String>()

    /** Records the release a response from [baseUrl] names; an absent or malformed value records nothing. */
    fun observe(baseUrl: String, value: String?) {
        val release = value?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_LENGTH && it.all { c -> c in '!'..'~' } }
            ?: return
        seen[origin(baseUrl)] = release
    }

    /** The release the last response from [baseUrl] in this process named, or null. */
    fun lastSeen(baseUrl: String): String? = seen[origin(baseUrl)]

    /**
     * Under the research stop, with the windows the same poll applied: returns this enrollment's refused rows to their
     * queues the first time [release] is seen. Each refused row is sent at most once per server release.
     */
    fun resendRefusedRows(context: Context, db: ChronicleDb, windows: QueueCaptureWindows, owner: UploadServerEntity,
                          release: String) {
        val prefs = EncryptedPrefsHelper.getEncryptedPrefs(context)
        val scope = ResearchErasureFence.enrollmentKey(owner)
        val current = prefs.getString(RELEASE, null).takeIf { prefs.getString(OWNER, null) == scope }
        val legacy = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val previous = if (legacy.all.isEmpty()) current else {
            val saved = current ?: legacy.getString("${owner.id}:${owner.createdAt}", null)
            if (saved != null && current == null) {
                checkLocalStoreWrite(prefs.edit().putString(OWNER, scope).putString(RELEASE, saved).commit())
            }
            checkLocalStoreWrite(context.deleteSharedPreferences(PREFS))
            saved
        }
        if (previous == release) return
        releaseRefusedRows(db, windows, UPLOAD_REJECTED_REASON, REFUSALS_KEPT_ASIDE)
        checkLocalStoreWrite(prefs.edit().putString(OWNER, scope).putString(RELEASE, release).commit())
    }

    /** Withdrawal and local erasure forget which release an enrollment saw. */
    fun clear(context: Context) {
        checkLocalStoreWrite(context.deleteSharedPreferences(PREFS))
        val prefs = EncryptedPrefsHelper.getEncryptedPrefs(context)
        checkLocalStoreWrite(prefs.edit().remove(OWNER).remove(RELEASE).commit())
    }

    private fun origin(baseUrl: String) = Utils.normalizeTrustedServerUrl(baseUrl) ?: baseUrl
}
