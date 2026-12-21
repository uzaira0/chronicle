package com.openlattice.chronicle.services.upload

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.storage.checkLocalStoreWrite
import com.openlattice.chronicle.utils.Utils
import java.io.IOException
import okhttp3.Request

/**
 * The Android build the enrolled study server hosts at [PAGE_PATH], for a copy of this app that Google Play did not
 * install: Play updates its own installs and nothing updates a downloaded one. When the app opens, and at most once a
 * day, one HEAD request reads [HEADER] from the hosted file. Nothing is downloaded or installed here; the notice only
 * opens the server's download page. A server that names no build offers nothing.
 */
internal object HostedBuild {
    /** The versionCode of the file at [FILE_PATH], which the server sends beside its SHA-256. */
    const val HEADER = "X-Chronicle-Android-Build"
    const val FILE_PATH = "/download-app/chronicle.apk"
    const val PAGE_PATH = "/download-app"
    const val DAY_MS = 24 * 60 * 60 * 1000L
    private const val GOOGLE_PLAY = "com.android.vending"
    private const val STORAGE = "hosted_android_build"
    private const val ASKED = "asked"
    private const val OFFERED = "offered"
    private const val RETRY_MS = 60 * 60 * 1000L
    // When a request got no answer. The next one waits an hour of this process, so an open screen does not repeat it.
    @Volatile private var unanswered: Long? = null

    fun installedByGooglePlay(context: Context): Boolean = runCatching {
        InstallerSource.installingPackage(context)
    }.getOrNull() == GOOGLE_PLAY

    /**
     * True a day after the server last answered. [saved] is that answer's `boot:elapsed:wall`. Within one boot only
     * time since boot counts, so setting the clock forward or back changes nothing. After a restart the wait is what the
     * clock says has passed, never less than the time since boot and never more than a day of it.
     */
    fun due(saved: String?, boot: Int, elapsed: Long, wall: Long): Boolean {
        val parts = saved?.split(':')?.map { it.toLongOrNull() ?: return true }?.takeIf { it.size == 3 } ?: return true
        val (savedBoot, start, then) = parts
        val waited = if (boot.toLong() == savedBoot && elapsed >= start) elapsed - start
            else maxOf(elapsed, (wall - then).coerceIn(0, DAY_MS))
        return waited >= DAY_MS
    }

    /** Asks [serverUrl] which build it hosts, when a day has passed since it last answered. Blocking; call off the main thread. */
    fun refresh(context: Context, serverUrl: String, wall: Long = System.currentTimeMillis()) {
        if (installedByGooglePlay(context)) return
        val origin = Utils.normalizeTrustedServerUrl(serverUrl) ?: return
        val server = Utils.hashForAnalytics(origin)
        val prefs = context.getSharedPreferences(STORAGE, Context.MODE_PRIVATE)
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        val asked = prefs.getString(ASKED, null)?.split(' ')?.takeIf { it.size == 2 && it[0] == server }?.get(1)
        val now = SystemClock.elapsedRealtime()
        if (!due(asked, boot, now, wall)) return
        unanswered?.let { if (now >= it && now - it < RETRY_MS) return }
        val build = try {
            Utils.createRetrofitAdapter(origin).callFactory()
                .newCall(Request.Builder().url(origin + FILE_PATH).head().build()).execute().use { answer ->
                    answer.header(HEADER)?.trim()?.toIntOrNull()?.takeIf { answer.isSuccessful && it > 0 } ?: 0
                }
        } catch (_: IOException) {
            unanswered = SystemClock.elapsedRealtime()
            return
        }
        unanswered = null
        prefs.edit().putString(ASKED, "$server $boot:${SystemClock.elapsedRealtime()}:$wall")
            .putString(OFFERED, "$server $build").apply()
    }

    /** The build [serverUrl] hosts when it is newer than this app and Google Play did not install this copy. */
    fun offered(context: Context, serverUrl: String): Int? {
        if (installedByGooglePlay(context)) return null
        val origin = Utils.normalizeTrustedServerUrl(serverUrl) ?: return null
        val saved = context.getSharedPreferences(STORAGE, Context.MODE_PRIVATE).getString(OFFERED, null)?.split(' ')
        if (saved?.size != 2 || saved[0] != Utils.hashForAnalytics(origin)) return null
        return saved[1].toIntOrNull()?.takeIf { it > BuildConfig.VERSION_CODE }
    }

    /** The download page of [serverUrl], which the notice opens in the browser. */
    fun page(serverUrl: String): String? = Utils.normalizeTrustedServerUrl(serverUrl)?.let { it + PAGE_PATH }

    /** Withdrawal and local erasure forget what the server offered and when it was asked. */
    fun clear(context: Context) {
        checkLocalStoreWrite(context.deleteSharedPreferences(STORAGE))
        unanswered = null
    }
}
