package com.openlattice.chronicle.services.upload

import android.content.Context
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.collection.state.QueueCaptureWindows
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.collection.state.releaseRefusedRows
import com.openlattice.chronicle.preferences.EncryptedPrefsHelper
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.SIZE_RETRY_PREFIX
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.checkLocalStoreWrite
import com.openlattice.chronicle.utils.Utils
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Why uploads wait for the study server, kept for the Uploads screen until they resume: the server named a release
 * older than this build works with ([older]), or it refused a whole upload request for the data types in [families].
 * [code] and [httpStatus] are the server's own answer and [refusedAt] its time on this phone's clock, for display only.
 */
internal data class ServerUpdateNote(
    val older: Boolean,
    val release: String?,
    val code: String? = null,
    val httpStatus: Int? = null,
    val refusedAt: String? = null,
    val families: Set<String> = emptySet(),
)

/**
 * The study server's release as it names itself in [HEADER] on its responses. A row the server refused by name (a 400
 * `UPLOAD_ROW_REJECTED` listing it in `rejectedRows`) stays in quarantine with the server's reason; when the status poll
 * finds a release this enrollment has not seen, those rows go back to their queues once, since the new server may accept
 * them. A server that names no release leaves them where they are.
 *
 * Every request names this build and [FLOOR], the oldest server release it works with. While the enrolled server names
 * an older release, upload runs send no data ([holdsUploads]); the rows stay queued under the usual storage rules. The
 * hold ends with the first reply from that server, to any request, that names a release at or above the floor ([note]);
 * the next run, or Upload Now, sends the rows.
 */
internal object ServerRelease {
    const val HEADER = "X-Chronicle-Server-Release"
    const val APP_BUILD_HEADER = "X-Chronicle-App-Build"
    const val MIN_SERVER_RELEASE_HEADER = "X-Chronicle-Min-Server-Release"
    /** The server's 400 for a request whose [MIN_SERVER_RELEASE_HEADER] is newer than the server itself. */
    const val SERVER_UPDATE_REQUIRED_CODE = "SERVER_UPDATE_REQUIRED"
    /** From `app/min-server-release.txt`, which the Play upload check reads too. */
    val FLOOR: String = BuildConfig.MIN_SERVER_RELEASE
    private const val MAX_CODE_LENGTH = 64
    private const val MAX_LENGTH = 64
    private const val PREFS = "chronicle_server_release"
    private const val OWNER = "server_release_enrollment"
    private const val RELEASE = "server_release_name"
    // Zero means restored, Long.MAX_VALUE waits for a new release. This one still awaits a clear window.
    private const val RELEASE_DUE = Long.MAX_VALUE - 1
    private val seen = ConcurrentHashMap<String, String>()
    /** Moves whenever a reply names a different release or the note changes, so the Uploads screen reads them again. */
    val changes: StateFlow<Int> = UpdateNoteStore.changed

    /** Records the release a response from [baseUrl] names; an absent or malformed value records nothing. */
    fun observe(baseUrl: String, value: String?) {
        val release = value?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_LENGTH && it.all { c -> c in '!'..'~' } }
            ?: return
        if (seen.put(origin(baseUrl), release) != release) UpdateNoteStore.changed.update { it + 1 }
    }

    /** The release the last response from [baseUrl] in this process named, or null. */
    fun lastSeen(baseUrl: String): String? = seen[origin(baseUrl)]

    /**
     * Under the research stop, with the windows the same poll applied: returns this enrollment's refused rows to their
     * queues once per release. A blocked size refusal stays due until a later poll clears the window.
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
        val changed = previous != release
        if (changed) releaseRefusedRows(db, windows, UPLOAD_REJECTED_REASON, REFUSALS_KEPT_ASIDE)
        db.runInTransaction {
            val sql = db.openHelper.writableDatabase
            // A fresh refusal replaces its timer, so a second poll cannot arm it again on this release.
            if (changed) sql.execSQL("""UPDATE lifecycle_state SET observedAt=? WHERE key IN (
                SELECT '$SIZE_RETRY_PREFIX' || id FROM local_data_quarantine
                WHERE reason IN (?,?) AND studyId=? AND participantId=? AND randomDeviceId=?
                AND instr(sourceId, ?)=1)""", arrayOf<Any>(RELEASE_DUE, SERVER_SIZE, PROXY_SIZE, owner.studyId,
                owner.participantId, owner.sourceRandomDeviceId, "${owner.backupDestination}:"))
            val pending = sql.query("SELECT key FROM lifecycle_state WHERE key GLOB '$SIZE_RETRY_PREFIX*' AND observedAt=?",
                arrayOf(RELEASE_DUE)).use { rows ->
                buildSet { while (rows.moveToNext()) add(rows.getString(0).removePrefix(SIZE_RETRY_PREFIX)) }
            }
            if (pending.isEmpty()) return@runInTransaction
            releaseRefusedRows(db, windows, SERVER_SIZE, emptyList(), pending::contains)
            releaseRefusedRows(db, windows, PROXY_SIZE, emptyList(), pending::contains)
        }
        if (!changed) return
        checkLocalStoreWrite(prefs.edit().putString(OWNER, scope).putString(RELEASE, release).commit())
    }

    /** Withdrawal and local erasure forget which release an enrollment saw and why its uploads waited. */
    fun clear(context: Context) {
        checkLocalStoreWrite(context.deleteSharedPreferences(PREFS))
        val prefs = EncryptedPrefsHelper.getEncryptedPrefs(context)
        synchronized(UpdateNoteStore.lock) {
            checkLocalStoreWrite(prefs.edit().remove(OWNER).remove(RELEASE).remove(NOTE_OWNER).remove(NOTE).commit())
            UpdateNoteStore.noted = null
        }
        seen.clear()
        UpdateNoteStore.changed.update { it + 1 }
    }

    /** True only when both names parse and [release] sorts before [floor]: no name, or an unreadable one, holds nothing. */
    fun olderThanFloor(release: String?, floor: String = FLOOR): Boolean {
        val server = ServerReleaseName.parse(release) ?: return false
        val needed = ServerReleaseName.parse(floor) ?: return false
        return server < needed
    }

    /**
     * After a status step the server answered: true while the release it names is older than [FLOOR], when the run
     * sends no upload. The note for the Uploads screen is written here and ends here, on the first newer release.
     */
    fun holdsUploads(context: Context, owner: UploadServerEntity): Boolean {
        val release = lastSeen(owner.url)
        val current = note(context, owner)
        if (olderThanFloor(release)) {
            if (current?.older != true || current.release != release) UpdateNoteStore.save(context, owner, ServerUpdateNote(true, release))
            return true
        }
        if (current?.older == true) UpdateNoteStore.save(context, owner, current.copy(older = false).takeIf { it.families.isNotEmpty() })
        return false
    }

    /**
     * A status step the server refused. True when it refused because it is older than this build (its 400
     * [SERVER_UPDATE_REQUIRED_CODE]): the run then holds as [holdsUploads] does and is not a failed upload.
     */
    fun statusRefusedAsOlder(context: Context, owner: UploadServerEntity, error: Throwable): Boolean {
        val status = uploadHttpStatus(error) ?: return false
        if (status != HTTP_BAD_REQUEST || serverErrorCode(error) != SERVER_UPDATE_REQUIRED_CODE) return false
        val current = note(context, owner)
        val release = lastSeen(owner.url)
        if (current?.older != true || current.release != release || current.code != SERVER_UPDATE_REQUIRED_CODE) {
            UpdateNoteStore.save(context, owner, ServerUpdateNote(true, release, SERVER_UPDATE_REQUIRED_CODE, status, now()))
        }
        return true
    }

    /**
     * The server refused a whole upload request of [family] with [status] and [code]; none of its rows was named, so all
     * stay queued. The Uploads screen shows this until [uploadAccepted] for the same data type.
     */
    fun uploadRefused(context: Context, owner: UploadServerEntity, family: LocalUploadModuleFamily, code: String?, status: Int) {
        val current = note(context, owner)
        val token = code?.takeIf { it.length <= MAX_CODE_LENGTH && it.all { c -> c.isLetterOrDigit() || c == '_' } }
        UpdateNoteStore.save(context, owner, ServerUpdateNote(
            older = current?.older == true || token == SERVER_UPDATE_REQUIRED_CODE, release = lastSeen(owner.url),
            code = token, httpStatus = status, refusedAt = now(), families = current?.families.orEmpty() + family.name,
        ))
    }

    /** The server accepted rows of [family] again; the note ends with its last refused data type. */
    fun uploadAccepted(context: Context, owner: UploadServerEntity, family: LocalUploadModuleFamily) {
        val current = note(context, owner) ?: return
        if (family.name !in current.families) return
        val rest = current.families - family.name
        UpdateNoteStore.save(context, owner, if (rest.isEmpty() && !current.older) null else current.copy(families = rest))
    }

    /**
     * Why this enrollment's uploads wait for the server, or null when they do not. A hold for an older server ends here
     * once any reply from it has named a release at or above [FLOOR]; an absent or unreadable name ends nothing.
     */
    fun note(context: Context, owner: UploadServerEntity): ServerUpdateNote? = synchronized(UpdateNoteStore.lock) {
        val current = UpdateNoteStore.stored(context, owner)
        val release = lastSeen(owner.url)
        if (current?.older != true || ServerReleaseName.parse(release) == null || olderThanFloor(release)) return current
        current.copy(older = false).takeIf { it.families.isNotEmpty() }.also { UpdateNoteStore.save(context, owner, it) }
    }

    private const val HTTP_BAD_REQUEST = 400
}

private const val NOTE_OWNER = "server_update_enrollment"
private const val NOTE = "server_update_note"

/** [request] with this build and the oldest server release it works with. */
internal fun ServerRelease.announce(request: Request): Request = request.newBuilder()
    .header(APP_BUILD_HEADER, "android/${BuildConfig.VERSION_CODE}")
    .header(MIN_SERVER_RELEASE_HEADER, FLOOR)
    .build()

private fun origin(baseUrl: String) = Utils.normalizeTrustedServerUrl(baseUrl) ?: baseUrl

private fun now() = OffsetDateTime.now(ZoneOffset.UTC).toString()

/** The [ServerUpdateNote] of the current enrollment, kept in encrypted preferences and cached by enrollment. */
private object UpdateNoteStore {
    val lock = Any()
    // The note as last read or written, by enrollment: every accepted batch asks whether one is open.
    @Volatile var noted: Pair<String, ServerUpdateNote?>? = null
    /** Backs [ServerRelease.changes]. */
    val changed = MutableStateFlow(0)

    fun stored(context: Context, owner: UploadServerEntity): ServerUpdateNote? = synchronized(lock) {
        val scope = ResearchErasureFence.enrollmentKey(owner)
        noted?.takeIf { it.first == scope }?.let { return it.second }
        val prefs = EncryptedPrefsHelper.getEncryptedPrefs(context)
        val saved = prefs.getString(NOTE, null).takeIf { prefs.getString(NOTE_OWNER, null) == scope }?.let(::decode)
        noted = scope to saved
        saved
    }

    fun save(context: Context, owner: UploadServerEntity, note: ServerUpdateNote?) {
        synchronized(lock) {
            if (stored(context, owner) == note) return
            val scope = ResearchErasureFence.enrollmentKey(owner)
            val edit = EncryptedPrefsHelper.getEncryptedPrefs(context).edit()
            if (note == null) edit.remove(NOTE_OWNER).remove(NOTE)
            else edit.putString(NOTE_OWNER, scope).putString(NOTE, encode(note))
            checkLocalStoreWrite(edit.commit())
            noted = scope to note
        }
        changed.update { it + 1 }
    }

    private fun encode(note: ServerUpdateNote): String = JSONObject().put("older", note.older).putOpt("release", note.release)
        .putOpt("code", note.code).putOpt("httpStatus", note.httpStatus).putOpt("refusedAt", note.refusedAt)
        .put("families", JSONArray(note.families.sorted())).toString()

    private fun decode(text: String): ServerUpdateNote? = runCatching {
        val json = JSONObject(text)
        val families = json.getJSONArray("families")
        ServerUpdateNote(json.getBoolean("older"), json.optString("release").ifEmpty { null },
            json.optString("code").ifEmpty { null }, json.optInt("httpStatus").takeIf { it != 0 },
            json.optString("refusedAt").ifEmpty { null }, List(families.length(), families::getString).toSet())
    }.getOrNull()
}
