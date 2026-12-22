package com.openlattice.chronicle.services.upload

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.openlattice.chronicle.MainActivity
import com.openlattice.chronicle.R
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.preferences.EncryptedPrefsHelper
import com.openlattice.chronicle.services.notifications.CHANNEL_ID
import com.openlattice.chronicle.services.notifications.notificationContext
import com.openlattice.chronicle.services.notifications.postNotificationIfPermitted
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.checkLocalStoreWrite

/** Under the update note's lock. At most one alert per hold and per rolling day across all upload queues. */
internal object ServerHoldNotice {
    const val ID = 47_007
    private const val POSTED_FOR = "server_hold_notice_owner"
    private const val LAST_ALERT = "server_hold_notice_time"

    fun sync(context: Context, owner: UploadServerEntity, note: ServerUpdateNote?) = bestEffort {
        val scope = ResearchErasureFence.enrollmentKey(owner)
        val prefs = EncryptedPrefsHelper.getEncryptedPrefs(context)
        val posted = prefs.getString(POSTED_FOR, null)
        if (note == null) {
            if (posted == scope) {
                // Recovery ends the episode, but a flapping server must not reset the daily limit.
                NotificationManagerCompat.from(context).cancel(ID)
                checkLocalStoreWrite(prefs.edit().remove(POSTED_FOR).commit())
            }
            return@bestEffort
        }
        if (posted == scope || scope != ResearchPersistenceGate.currentOwnerKey()) return@bestEffort
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        val elapsed = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        if (!HostedBuild.due(prefs.getString(LAST_ALERT, null), boot, elapsed, wall)) return@bestEffort
        // Reserve before notifying so a process death or a failed write cannot cause repeated alerts.
        checkLocalStoreWrite(prefs.edit().putString(POSTED_FOR, scope)
            .putString(LAST_ALERT, "$boot:$elapsed:$wall").commit())
        if (!post(context)) checkLocalStoreWrite(forget(prefs.edit()).commit())
    }

    fun forget(edit: SharedPreferences.Editor): SharedPreferences.Editor = edit.remove(POSTED_FOR).remove(LAST_ALERT)

    fun cancel(context: Context) = bestEffort {
        NotificationManagerCompat.from(context).cancel(ID)
    }

    // Android notifications and encrypted preferences can both fail. Neither may interrupt an upload or erasure.
    @Suppress("TooGenericExceptionCaught")
    private fun bestEffort(action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            Log.w("ServerHoldNotice", "Could not refresh upload notice: ${error.javaClass.simpleName}")
        }
    }

    private fun post(context: Context): Boolean {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(MainActivity.EXTRA_SELECT_TAB, R.id.nav_uploads)
        val pending = PendingIntent.getActivity(context, ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val localized = context.notificationContext()
        val text = localized.getString(R.string.server_hold_notice)
        val notification = NotificationCompat.Builder(localized, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle(localized.getString(R.string.app_name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        return postNotificationIfPermitted(context, ID, notification)
    }
}
