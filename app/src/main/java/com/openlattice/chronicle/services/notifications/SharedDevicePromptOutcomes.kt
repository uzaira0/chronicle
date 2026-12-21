package com.openlattice.chronicle.services.notifications

import android.content.Context
import android.content.SharedPreferences
import com.openlattice.chronicle.collection.SharedDevicePromptOutcome
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.services.upload.recordChronicleDiagnostic
import com.openlattice.chronicle.storage.DiagnosticDetail
import java.util.UUID

private const val PROMPT_PREFS = "chronicle_shared_device_prompt"
private const val KEY_OPEN_PROMPT = "open_prompt_id"
private const val KEY_OPEN_PROMPT_AT = "open_prompt_shown_at"

/**
 * The outcome names are the contract's [SharedDevicePromptOutcome]; the answer itself is never recorded here.
 * Follows each Shared Device Use prompt from posting to its end and records every step as a SHARED_DEVICE_PROMPT
 * diagnostic with the prompt's id. A prompt still open when the next one is posted ended UNANSWERED; one tapped and
 * answered ended ANSWERED; one swiped away ended DISMISSED. Only the open prompt's id is kept, in app-private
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
    /** A new prompt was handed to the notification manager; returns its id. */
    fun shown(nowMillis: Long = System.currentTimeMillis()): String = recordUnderLease {
        prefs.getString(KEY_OPEN_PROMPT, null)?.let { record(it, SharedDevicePromptOutcome.UNANSWERED, nowMillis) }
        val id = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_OPEN_PROMPT, id).putLong(KEY_OPEN_PROMPT_AT, nowMillis).commit()
        record(id, SharedDevicePromptOutcome.SHOWN, nowMillis)
        id
    }

    /** When the prompt still open was shown, or null when none is open (Shared Device Use promptedAt). */
    fun openPromptShownAt(): Long? = synchronized(LOCK) {
        if (prefs.getString(KEY_OPEN_PROMPT, null) == null || !prefs.contains(KEY_OPEN_PROMPT_AT)) null
        else prefs.getLong(KEY_OPEN_PROMPT_AT, 0)
    }

    /** The participant answered; counts only for a prompt that is still open. */
    fun answered(nowMillis: Long = System.currentTimeMillis()) = end(SharedDevicePromptOutcome.ANSWERED, nowMillis)

    /** The prompt was swiped away. */
    fun dismissed(nowMillis: Long = System.currentTimeMillis()) = end(SharedDevicePromptOutcome.DISMISSED, nowMillis)

    // Posting already holds the read lease. Take it before LOCK on every diagnostic path, so a
    // queued stop cannot block an answer holding LOCK while posting waits for it.
    private fun <T> recordUnderLease(action: () -> T): T =
        ResearchPersistenceGate.withReadLease { synchronized(LOCK, action) }

    private fun end(outcome: SharedDevicePromptOutcome, nowMillis: Long) = recordUnderLease {
        val id = prefs.getString(KEY_OPEN_PROMPT, null) ?: return@recordUnderLease
        prefs.edit().remove(KEY_OPEN_PROMPT).remove(KEY_OPEN_PROMPT_AT).commit()
        record(id, outcome, nowMillis)
    }

    companion object {
        /** One lock for every instance: the unlock, dismissal and answer paths run on different threads. */
        private val LOCK = Any()
        fun of(context: Context) = SharedDevicePromptOutcomes(context.applicationContext)
    }
}
