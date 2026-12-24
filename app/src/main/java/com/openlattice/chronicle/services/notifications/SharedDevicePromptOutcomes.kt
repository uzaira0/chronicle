package com.openlattice.chronicle.services.notifications

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.openlattice.chronicle.R
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.SharedDevicePromptOutcome
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.services.upload.recordChronicleDiagnostic
import com.openlattice.chronicle.storage.DiagnosticDetail
import com.openlattice.chronicle.utils.recoverLocalFailure
import java.util.UUID

private const val PROMPT_PREFS = "chronicle_shared_device_prompt"
private const val KEY_OPEN_PROMPT = "open_prompt_id"
private const val KEY_OPEN_PROMPT_AT = "open_prompt_shown_at"

/**
 * The outcome names are the contract's [SharedDevicePromptOutcome]; the answer itself is never recorded here.
 * Follows each Shared Device Use prompt from posting to its end and records every step as a SHARED_DEVICE_PROMPT
 * diagnostic with the prompt's id. A prompt still open when the next one is posted ended UNANSWERED; an answer from either
 * screen ended ANSWERED; one swiped away ended DISMISSED. Only the open prompt's id is kept, in app-private
 * preferences, and it is cleared when the prompt ends.
 */
class SharedDevicePromptOutcomes(private val context: Context, private val prefs: SharedPreferences =
    context.getSharedPreferences(PROMPT_PREFS, Context.MODE_PRIVATE),
    private val record: (String, SharedDevicePromptOutcome, Long) -> Unit = { id, outcome, at ->
        recordChronicleDiagnostic(context, LocalOperationalIssue.SHARED_DEVICE_PROMPT,
            DiagnosticDetail(promptId = id, promptOutcome = outcome.name), at, "$id:${outcome.name}",
            LocalUploadModuleFamily.SHARED_DEVICE_USE)
    },
) {
    /** A swipe may arrive immediately. Publish the prompt id before allowing its dismissal to run. */
    internal fun post(notify: (String) -> Boolean): Boolean = recordUnderLease {
        val id = UUID.randomUUID().toString()
        if (!notify(id)) return@recordUnderLease false
        shown(id, System.currentTimeMillis())
        true
    }

    fun shown(nowMillis: Long = System.currentTimeMillis()): String = recordUnderLease {
        shown(UUID.randomUUID().toString(), nowMillis)
    }

    private fun shown(id: String, nowMillis: Long): String {
        prefs.getString(KEY_OPEN_PROMPT, null)?.let { record(it, SharedDevicePromptOutcome.UNANSWERED, nowMillis) }
        prefs.edit().putString(KEY_OPEN_PROMPT, id).putLong(KEY_OPEN_PROMPT_AT, nowMillis).commit()
        record(id, SharedDevicePromptOutcome.SHOWN, nowMillis)
        return id
    }

    /** When the prompt still open was shown, or null when none is open (Shared Device Use promptedAt). */
    fun openPromptShownAt(): Long? = synchronized(LOCK) {
        if (prefs.getString(KEY_OPEN_PROMPT, null) == null || !prefs.contains(KEY_OPEN_PROMPT_AT)) null
        else prefs.getLong(KEY_OPEN_PROMPT_AT, 0)
    }

    /**
     * Both screens save here. Serialize the write and prompt consumption with swipe resets, even when
     * both events have the same timestamp. Keep the question available if admission or the write fails.
     */
    internal fun answer(save: (Long?) -> ModuleResult): ModuleResult = recordUnderLease {
        val result = save(openPromptShownAt())
        if (result is ModuleResult.Ok && end(SharedDevicePromptOutcome.ANSWERED)) {
            cancelPrompt()
        }
        result
    }

    /** Dismissing a prompt through Settings is not a swipe. Serialize with both a tap and an unlock. */
    internal fun retire() = recordUnderLease {
        if (end(SharedDevicePromptOutcome.UNANSWERED)) cancelPrompt()
    }

    private fun cancelPrompt() {
        // The save already committed. A notification service failure must not invite a second save.
        recoverLocalFailure<Unit>({
            NotificationManagerCompat.from(context).cancel(
                IDENTIFY_USER_NOTIFICATION_TAG, context.resources.getInteger(R.integer.identify_user_notification_id),
            )
        }) { Log.w("SharedDevicePrompt", "Could not cancel answered prompt: ${it.javaClass.simpleName}") }
    }

    /** Keep the prompt lock until the reset completes so it cannot race past a subsequent answer. */
    internal fun dismiss(promptId: String, reset: () -> ModuleResult): ModuleResult? = recordUnderLease {
        if (end(SharedDevicePromptOutcome.DISMISSED, promptId)) reset() else null
    }

    // Posting already holds the read lease. Take it before LOCK on every diagnostic path, so a
    // queued stop cannot block an answer holding LOCK while posting waits for it.
    private fun <T> recordUnderLease(action: () -> T): T =
        ResearchPersistenceGate.withReadLease { synchronized(LOCK, action) }

    private fun end(outcome: SharedDevicePromptOutcome, expectedId: String? = null): Boolean {
        val id = prefs.getString(KEY_OPEN_PROMPT, null) ?: return false
        if (expectedId != null && expectedId != id) return false
        prefs.edit().remove(KEY_OPEN_PROMPT).remove(KEY_OPEN_PROMPT_AT).commit()
        record(id, outcome, System.currentTimeMillis())
        return true
    }

    companion object {
        /** One lock for every instance: the unlock, dismissal and answer paths run on different threads. */
        private val LOCK = Any()
        fun of(context: Context) = SharedDevicePromptOutcomes(context.applicationContext)
    }
}
