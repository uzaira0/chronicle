package com.openlattice.chronicle.services

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.openlattice.chronicle.R
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.services.notifications.CHANNEL_ID
import com.openlattice.chronicle.services.notifications.notificationContext
import com.openlattice.chronicle.services.notifications.postNotificationIfPermitted
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.services.upload.recordForExpectedOwner
import com.openlattice.chronicle.storage.UploadServerEntity

private const val BATTERY_RESTRICTION_NOTIFICATION_ID = 47_006

internal fun Context.isCollectionBackgroundRestricted(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
        getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true

/** Tracks the enrollment this service was collecting for before Android stopped it. */
internal class ForegroundCollectionAccess(private val family: LocalUploadModuleFamily) {
    private var owner: UploadServerEntity? = null
    private var reportedRestriction = false
    @Volatile var stopRequested = false

    fun collecting(context: Context) {
        val collectingOwner = ResearchPersistenceGate.captureOwner(context)
        if (owner != collectingOwner) reportedRestriction = false
        owner = collectingOwner
        if (!context.isCollectionBackgroundRestricted()) {
            reportedRestriction = false
            NotificationManagerCompat.from(context).cancel(BATTERY_RESTRICTION_NOTIFICATION_ID)
        } else if (owner != null && !reportedRestriction) {
            reportedRestriction = true
            reportCollectionServiceLoss(context, owner, family, restricted = true)
        }
    }

    fun destroyed(context: Context) {
        if (stopRequested || owner == null) return
        val restricted = context.isCollectionBackgroundRestricted()
        if (!restricted || !reportedRestriction) reportCollectionServiceLoss(context, owner, family, restricted)
    }
}

internal fun reportCollectionServiceLoss(
    context: Context, owner: UploadServerEntity?, family: LocalUploadModuleFamily, restricted: Boolean,
) {
    if (owner == null) return
    ResearchPersistenceGate.executeAsync {
        recordForExpectedOwner(context, owner, family, LocalOperationalIssue.COLLECTION_ACCESS_MISSING, 1) {
            if (restricted && context.isCollectionBackgroundRestricted()) notifyBatteryRestriction(context)
        }
    }
}

private fun notifyBatteryRestriction(context: Context) {
    val settings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    val pending = PendingIntent.getActivity(context, BATTERY_RESTRICTION_NOTIFICATION_ID, settings,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val localized = context.notificationContext()
    val text = localized.getString(R.string.notif_battery_restricted)
    val notification = NotificationCompat.Builder(localized, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_stat_notification)
        .setContentTitle(localized.getString(R.string.notif_action_needed))
        .setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(text))
        .setOnlyAlertOnce(true)
        .setAutoCancel(true)
        .setContentIntent(pending)
        .build()
    postNotificationIfPermitted(context, BATTERY_RESTRICTION_NOTIFICATION_ID, notification)
}
