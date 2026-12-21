package com.openlattice.chronicle.services.upload

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.openlattice.chronicle.R
import com.openlattice.chronicle.SilenceFormActivity
import com.openlattice.chronicle.api.deviceModelHeaderValue
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.StudyPhoneSettings
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.preferences.EncryptedPrefsHelper
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.services.notifications.CHANNEL_ID
import com.openlattice.chronicle.services.notifications.notificationContext
import com.openlattice.chronicle.services.notifications.postNotificationIfPermitted
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.checkLocalStoreWrite
import com.openlattice.chronicle.study.SilenceFormAnswer
import com.openlattice.chronicle.study.SilenceReason
import com.openlattice.chronicle.time.ServerClock
import com.openlattice.chronicle.utils.Utils.getPendingIntentMutabilityFlag
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The study's silence form (SilenceForm setting, [StudyPhoneSettings.silentAfterHours]): when this phone has delivered
 * nothing to the study server for longer than the study's length, Chronicle shows one notification; its form asks why
 * (phone off, lost, broken, with someone else). The answer is saved first and sent through
 * POST .../participant/{participantId}/silence-form ([send]), retried until accepted or permanently refused.
 * Silence is measured on the phone from the last upload the server accepted ([delivered]).
 */
object SilenceForm {
    private const val TAG = "SilenceForm"
    private const val PREFS = "chronicle_silence_form"
    private const val PREFIX = "silence_form."
    private const val LAST_DELIVERY = PREFIX + "last_delivery"
    private const val ASKED_FOR = PREFIX + "asked_for"
    private const val PENDING_FORM = PREFIX + "pending_form"
    private const val PENDING_SILENT_SINCE = PREFIX + "pending_silent_since"
    private const val PENDING_ANSWERED_AT = PREFIX + "pending_answered_at"
    private const val PENDING_REASON = PREFIX + "pending_reason"
    private val formKeys = listOf(LAST_DELIVERY, ASKED_FOR, PENDING_FORM, PENDING_SILENT_SINCE, PENDING_ANSWERED_AT, PENDING_REASON)
    internal const val NOTIFICATION_ID = 0x5113

    /** The reasons the form offers, in its order (SilenceFormSetting). */
    val REASONS = listOf(SilenceReason.PHONE_OFF, SilenceReason.LOST, SilenceReason.BROKEN, SilenceReason.WITH_SOMEONE_ELSE)

    /** Keep the original retry ID and timestamps until the encrypted copy is durable. */
    @Synchronized
    internal fun migrate(context: Context, destination: SharedPreferences? = null) {
        val previous = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = previous.all
        if (saved.isEmpty()) return
        val secure = destination ?: EncryptedPrefsHelper.getEncryptedPrefs(context.applicationContext)
        // A leftover file must never resurrect a settled answer or mix two forms on retry.
        val source = if (formKeys.any(secure::contains)) secure.all else saved.mapKeys { PREFIX + it.key }
        val edit = secure.edit()
        for (key in formKeys) {
            val value = source[key] ?: continue
            if (key == PENDING_FORM || key == PENDING_REASON) edit.putString(key, value as String)
            else edit.putLong(key, value as Long)
        }
        checkLocalStoreWrite(edit.commit())
        checkLocalStoreWrite(context.applicationContext.deleteSharedPreferences(PREFS))
    }

    /** The server accepted an upload at [atMillis]: the silence, if any, ended. */
    @Synchronized
    fun delivered(context: Context, atMillis: Long = ServerClock.nowMillis(context)) {
        checkLocalStoreWrite(prefs(context).edit().putLong(LAST_DELIVERY, atMillis).commit())
    }

    /** The start of the silence the open form asks about, or null when none is open. */
    @Synchronized
    fun silentSince(context: Context): Long? {
        val prefs = prefs(context)
        val asked = prefs.getLong(ASKED_FOR, Long.MIN_VALUE)
        return asked.takeIf { it != Long.MIN_VALUE && it != prefs.getLong(PENDING_SILENT_SINCE, Long.MIN_VALUE) }
    }

    /**
     * Called at each sync, before its upload. Posts the notification once for a silence longer than the study's length;
     * the first check after enrollment or after the study turns the form on starts the count. Returns true when posted.
     */
    @Synchronized
    fun checkSilence(context: Context, nowMillis: Long = ServerClock.nowMillis(context)): Boolean {
        val appContext = context.applicationContext
        val hours = StudyPhoneSettings.silentAfterHours(appContext) ?: return false
        val prefs = prefs(appContext)
        // A data upload can succeed while the form endpoint is unavailable. Keep the old answer until it settles.
        if (prefs.contains(PENDING_FORM) || EnrollmentSettings(appContext).getParticipationStatus() != ParticipationStatus.ENROLLED) {
            return false
        }
        val since = prefs.getLong(LAST_DELIVERY, Long.MIN_VALUE)
        if (since == Long.MIN_VALUE) {
            delivered(appContext, nowMillis)
            return false
        }
        val due = nowMillis - since > TimeUnit.HOURS.toMillis(hours.toLong()) &&
            prefs.getLong(ASKED_FOR, Long.MIN_VALUE) != since &&
            !waitingForServerUpdate(appContext)
        // A blocked notification leaves this silence eligible for a later sync.
        val posted = due && post(appContext)
        if (posted) checkLocalStoreWrite(prefs.edit().putLong(ASKED_FOR, since).commit())
        return posted
    }

    private fun post(context: Context): Boolean {
        val open = PendingIntent.getActivity(context, NOTIFICATION_ID,
            Intent(context, SilenceFormActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK },
            getPendingIntentMutabilityFlag(PendingIntent.FLAG_UPDATE_CURRENT))
        val localized = context.notificationContext()
        val message = localized.getString(R.string.silence_form_notification_message)
        val notification = NotificationCompat.Builder(localized, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setColor(ContextCompat.getColor(context, R.color.colorPrimary))
            .setContentTitle(localized.getString(R.string.silence_form_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        return postNotificationIfPermitted(context, NOTIFICATION_ID, notification)
    }

    enum class AnswerResult { STALE, PENDING, SETTLED }

    /** The participant answered [reason] at [atMillis] for the open silence; saved first, then sent. */
    fun answer(context: Context, reason: SilenceReason, atMillis: Long = ServerClock.nowMillis(context),
               expectedSince: Long? = null): AnswerResult {
        require(reason in REASONS) { "the form does not offer $reason" }
        val appContext = context.applicationContext
        val saved = ResearchPersistenceGate.withReadLease { saveAnswer(appContext, reason, atMillis, expectedSince) }
        return when {
            !saved -> AnswerResult.STALE
            send(appContext) -> AnswerResult.SETTLED
            else -> AnswerResult.PENDING
        }
    }

    @Synchronized
    private fun saveAnswer(appContext: Context, reason: SilenceReason, atMillis: Long, expectedSince: Long?): Boolean {
        val since = silentSince(appContext) ?: return false
        if (expectedSince != null && expectedSince != since) return false
        checkLocalStoreWrite(prefs(appContext).edit()
            .putString(PENDING_FORM, UUID.randomUUID().toString())
            .putLong(PENDING_SILENT_SINCE, since)
            .putLong(PENDING_ANSWERED_AT, atMillis)
            .putString(PENDING_REASON, reason.name)
            .commit())
        NotificationManagerCompat.from(appContext).cancel(NOTIFICATION_ID)
        return true
    }

    /** Sends the saved answer, if any; returns true when nothing is left to send. */
    fun send(context: Context): Boolean = ResearchPersistenceGate.withReadLease { sendPending(context) }

    private fun sendPending(context: Context): Boolean {
        val appContext = context.applicationContext
        val prefs = prefs(appContext)
        val answer = synchronized(this) {
            val formId = prefs.getString(PENDING_FORM, null) ?: return true
            check(prefs.contains(PENDING_SILENT_SINCE) && prefs.contains(PENDING_ANSWERED_AT))
            SilenceFormAnswer(formId, utc(prefs.getLong(PENDING_SILENT_SINCE, 0)),
                utc(prefs.getLong(PENDING_ANSWERED_AT, 0)), SilenceReason.valueOf(checkNotNull(prefs.getString(PENDING_REASON, null))))
        }
        val server = exactActiveEnrollmentServer(appContext, ChronicleDb.getInstance(appContext)) ?: return false
        return sendParticipantAnswer(TAG, silenceForm = true, send = {
            UploadWorker.getChronicleStudyApi(server.url).recordSilenceForm(UUID.fromString(server.studyId),
                server.participantId, server.sourceRandomDeviceId, server.apiKey, deviceModelHeaderValue(), answer)
        }) {
            synchronized(this) {
                if (prefs.getString(PENDING_FORM, null) == answer.formId) {
                    checkLocalStoreWrite(prefs.edit().remove(PENDING_FORM).remove(PENDING_ANSWERED_AT).remove(PENDING_REASON).commit())
                }
            }
        }
    }

    /** The enrollment ended: nothing of its silence form stays. */
    @Synchronized
    fun clear(context: Context) {
        NotificationManagerCompat.from(context.applicationContext).cancel(NOTIFICATION_ID)
        checkLocalStoreWrite(context.applicationContext.deleteSharedPreferences(PREFS))
        val secure = EncryptedPrefsHelper.getEncryptedPrefs(context.applicationContext)
        checkLocalStoreWrite(secure.edit().apply { formKeys.forEach(::remove) }.commit())
    }
}

private fun prefs(context: Context) = EncryptedPrefsHelper.getEncryptedPrefs(context.applicationContext).also {
    SilenceForm.migrate(context, it)
}

private fun utc(millis: Long) = OffsetDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC)

// The server may have announced its old release before the status poll, or refused the poll
// without naming a release. In either case the participant cannot resolve the hold.
private fun waitingForServerUpdate(context: Context): Boolean {
    val server = exactActiveEnrollmentServer(context, ChronicleDb.getInstance(context)) ?: return false
    return ServerRelease.olderThanFloor(ServerRelease.lastSeen(server.url)) || ServerRelease.note(context, server)?.older == true
}
