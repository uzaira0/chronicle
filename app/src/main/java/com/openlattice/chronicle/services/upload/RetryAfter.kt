package com.openlattice.chronicle.services.upload

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import com.openlattice.chronicle.generated.ChronicleHeaders
import com.openlattice.chronicle.utils.Utils
import java.io.IOException
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import retrofit2.Invocation
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST

// The synchronous call adapter otherwise drops the Retry-After header.
internal class EnrollmentConsentWait : IOException() {
    companion object {
        const val DELAY_MS = 5_000L
        /** Longest wait for the consent copy before the attempt goes to the retry screen; the server holds up to 20 s. */
        const val LIMIT_MS = 60_000L
    }
}

/** Shared by interactive and collected requests, including retries made by another worker. */
internal object RetryAfter : Interceptor {
    private const val STORAGE = "network_retry_after"
    @Volatile private var application: Application? = null

    // The process can start before unlock. Open credential storage only on a network call.
    fun prepare(app: Application) {
        application = app
    }

    // OkHttp parses 503 seconds as an Int before returning from its internal retry loop.
    val boundSeconds = Interceptor { chain ->
        val response = chain.proceed(chain.request())
        val seconds = response.header("Retry-After")
        if (response.code == 503 && overflowsInt(seconds)) {
            response.newBuilder().header("Retry-After", "3600").build()
        } else response
    }

    /** A delay in seconds, written only with digits, too long for the Int OkHttp parses it into. */
    private fun overflowsInt(seconds: String?): Boolean =
        seconds != null && seconds.length >= 10 && seconds.all { it in '0'..'9' } && seconds.toIntOrNull() == null

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val app = application ?: return chain.proceed(request)
        val prefs = app.getSharedPreferences(STORAGE, Context.MODE_PRIVATE)
        val boot = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
        val origin = with(request.url) { "$scheme://$host:$port" }
        val server = Utils.hashForAnalytics(origin)
        val operation = Utils.hashForAnalytics("$origin ${request.method} ${request.route()}")
        synchronized(this) {
            val now = SystemClock.elapsedRealtime()
            if (prefs.remaining(server, boot, now) > 0 || prefs.remaining(operation, boot, now) > 0) {
                throw IOException("Chronicle Retry-After wait in progress")
            }
        }

        val response = chain.proceed(request)
        if (response.code != 429 && response.code != 503) return response
        val delay = response.headers.retryDelayMillis()?.takeIf { it > 0 } ?: return response
        val key = if (response.code == 503 && response.serverUnavailable()) server else operation
        prefs.rememberWait(response, key, boot, delay)
        if (key == server && delay == EnrollmentConsentWait.DELAY_MS &&
            request.header(ChronicleHeaders.ENROLLMENT_ATTEMPT_ID_HEADER) != null) {
            response.close()
            throw EnrollmentConsentWait()
        }
        return response
    }

    private fun SharedPreferences.rememberWait(response: Response, key: String, boot: Int, delay: Long) {
        synchronized(this@RetryAfter) {
            val now = SystemClock.elapsedRealtime()
            // An earlier in-flight request can finish later with a shorter wait.
            if (delay > remaining(key, boot, now) && !edit().putString(key, "$boot:$now:$delay").commit()) {
                response.close()
                throw IOException("Could not persist Chronicle Retry-After")
            }
        }
    }

    // Use the operation template across studies, participants and overloaded upload methods.
    private fun Request.route(): String {
        val api = tag(Invocation::class.java)?.method()
        return api?.getAnnotation(POST::class.java)?.value
            ?: api?.getAnnotation(GET::class.java)?.value
            ?: api?.getAnnotation(DELETE::class.java)?.value
            ?: url.encodedPath
    }

    private fun Response.serverUnavailable(): Boolean = try {
        peekBody(8192).use { JSONObject(it.string()).opt("type") == "SERVICE_UNAVAILABLE" }
    } catch (_: JSONException) {
        false
    } catch (_: IOException) {
        false
    }

    // Neither a wall-clock adjustment nor a reboot can end a wait early. On a new boot
    // count only time since boot, never extending the wait beyond the original interval.
    private fun SharedPreferences.remaining(key: String, boot: Int, now: Long): Long {
        val saved = getString(key, null) ?: return 0
        val (previousBoot, start, delay) = saved.split(':')
        val begin = start.toLong()
        val elapsed = if (boot == previousBoot.toInt() && now >= begin) now - begin else now
        val left = delay.toLong() - elapsed
        if (left <= 0) edit().remove(key).apply()
        return left
    }
}
