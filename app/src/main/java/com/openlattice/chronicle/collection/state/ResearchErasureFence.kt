package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.storage.LocalStoreRecoveryManager
import java.security.MessageDigest
import java.util.WeakHashMap
import java.time.Instant

import com.openlattice.chronicle.storage.checkLocalStoreWrite
import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.data.CaptureWindow
import com.openlattice.chronicle.data.HardStop
import com.openlattice.chronicle.time.ServerClock
import com.openlattice.chronicle.time.UsageClockFrameTracker
import com.openlattice.chronicle.collection.usage.UsageClockFrame
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.serialization.JsonSerializer

/**
 * Durable epochs and replay intent. Mutations belong to ResearchPersistenceGate.stop.
 *
 * The phone-timed stops (the required-decline halt, each module's stopped intervals) are compared with UsageStats
 * times, which Android moves by every wall-clock step. Each keeps the [UsageClockFrameTracker] reading of when it was
 * recorded and moves by the steps since, so it keeps covering the same history.
 */
class ResearchErasureFence(
    private val context: Context,
    private val clockFrame: UsageClockFrameTracker = UsageClockFrameTracker.of(context),
) {
    private val prefs = context.applicationContext.also(LocalSourceIdMigration::ensure)
        .getSharedPreferences(LocalSourceIdMigration.ERASURE_FENCE_PREFS, Context.MODE_PRIVATE)

    fun generation(module: AndroidCollectionSource): Long = prefs.getLong("generation:${module.id}", 0)
    fun settingsGeneration(): Long = prefs.getLong("settings_generation", 0)

    /**
     * The earliest capture time [module] admits, on this phone's current wall clock. After an acceptance it is the
     * consent instant on the server's clock ([accepted]), converted on every read so a later manual clock change moves
     * it with the phone; until the server's clock places that instant, the phone's own time at the acceptance.
     */
    fun floor(module: AndroidCollectionSource): Long {
        val consent = prefs.getLong(CONSENT_SERVER + module.id, Long.MIN_VALUE)
        return if (consent == Long.MIN_VALUE) prefs.getLong("floor:${module.id}", 0)
        else ServerClock.of(context).toPhone(Instant.ofEpochMilli(consent))
    }
    fun pending(): Set<AndroidCollectionSource> = prefs.getStringSet("pending", emptySet()).orEmpty()
        .mapNotNull(AndroidCollectionSource::fromIdOrNull).toSet()

    fun hasPendingErasures(): Boolean = pending().isNotEmpty() || prefs.contains("pending_recovery_scope")

    fun completeAfterVerifiedReset() {
        val editor = prefs.edit().remove("pending")
        pending().forEach {
            editor.remove("pending_state:${it.id}").remove("pending_owner:${it.id}")
        }
        checkLocalStoreWrite(editor.commit())
    }

    /** Survives reset/process death until every indivisible recovery artifact is removed. */
    fun markRecoveryErasure(ownerScope: String?) {
        checkLocalStoreWrite(prefs.edit().putString("pending_recovery_scope", ownerScope ?: "unknown").commit())
    }

    fun replayRecoveryErasure(context: Context) {
        if (!prefs.contains("pending_recovery_scope")) return
        LocalStoreRecoveryManager.erasePendingRecoveryArtifacts(context,
            prefs.getString("pending_recovery_scope", null)?.takeUnless { it == "unknown" })
        checkLocalStoreWrite(prefs.edit().remove("pending_recovery_scope").commit())
    }

    fun settingsChanged() {
        checkLocalStoreWrite(prefs.edit().putLong("settings_generation", settingsGeneration() + 1).commit())
    }

    /** Commit before changing decisions: interruption can close admission, never lose erasure. */
    fun erase(modules: Set<AndroidCollectionSource>, durableIntent: Boolean = true, now: Long = System.currentTimeMillis(),
              states: Collection<CollectionModuleState> = emptyList(), ownerKey: String? = null, installedEnrollment: String? = null,
              hardStopGeneration: Long = UNSEEN_HARD_STOP) {
        val editor = prefs.edit().putLong("settings_generation", settingsGeneration() + 1)
        if (installedEnrollment != null) {
            editor.putString("installed_enrollment", installedEnrollment)
                .remove(SUSPENDED_AT).remove(SUSPENDED_AT + STOP_FRAME).remove(SUSPENDED_ELAPSED).remove(SUSPENSIONS)
                .remove(COLLECTING).remove(CAPTURE_WINDOWS).remove(CAPTURE_WINDOWS_EPOCH)
                .remove(HARD_STOP_AT).putLong(HARD_STOP_SEEN, hardStopGeneration)
                .remove(ENROLLMENT_STOP_OWNER).remove(ENROLLMENT_STOP_GENERATION)
            prefs.all.keys.filter { key -> listOf(STOPPED_AT, STOPPED_ELAPSED, STOPS).any(key::startsWith) }
                .forEach(editor::remove)
        }
        modules.forEach { module ->
            if (durableIntent && module !in pending()) editor.putString("pending_owner:${module.id}", ownerKey)
            editor.putLong("generation:${module.id}", generation(module) + 1)
                .putLong("floor:${module.id}", now)
                .remove(CONSENT_SERVER + module.id).remove(CONSENT_ELAPSED + module.id).remove(CONSENT_BOOT + module.id)
        }
        states.filter { it.moduleId in modules }.forEach {
            editor.putString("pending_state:${it.moduleId.id}", JsonSerializer.toJson(it))
        }
        if (durableIntent) editor.putStringSet("pending", (pending() + modules).map { it.id }.toSet())
        checkLocalStoreWrite(editor.commit()) { "Unable to commit research erasure intent" }
        val affected = synchronized(observers) {
            observers.entries.mapNotNull { entry -> entry.key.takeIf { entry.value.any(modules::contains) } }
        }
        affected.forEach { observer -> observer.eraseResearchObservations() }
    }

    /**
     * The required-decline halt, a decision made on this phone and timed on its own clock. Pause, completion,
     * archive and the processing block are the server's windows instead ([recordCaptureWindows]).
     */
    fun reconcileHaltSuspension(halted: Boolean, now: Long = System.currentTimeMillis(),
                                elapsed: Long = SystemClock.elapsedRealtime()) {
        if (halted == prefs.contains(SUSPENDED_AT)) return
        val editor = prefs.edit()
        val frame = clockFrame.observe()
        if (halted) editor.openStop(SUSPENDED_AT, SUSPENDED_ELAPSED, now, elapsed, frame)
        else editor.closeStop(prefs, SUSPENDED_AT, SUSPENDED_ELAPSED, SUSPENSIONS, now, elapsed, frame)
        checkLocalStoreWrite(editor.commit())
    }

    val suspendedIntervals: List<LongRange> get() = localSuspensions() + captureWindows()

    private fun localSuspensions(): List<LongRange> {
        val frame = clockFrame.observe()
        return prefs.closedIntervals(SUSPENSIONS, frame) +
            if (prefs.contains(SUSPENDED_AT)) listOf(prefs.openedAt(SUSPENDED_AT, frame)..Long.MAX_VALUE) else emptyList()
    }

    /**
     * The server's closed capture windows as its status poll published them, kept on the server's clock and
     * converted on every read, so a later clock measurement or manual clock change moves them with the phone.
     *
     * With them, the latest hard stop (Mark not enrolled or withdrawal): everything captured before it is one more
     * window, so a phone that missed the stop (enrolled again before it polled) never uploads, nor reads again, its
     * pre-stop backlog. The stop never moves earlier (a server restored from an older backup), so a dropped row never
     * comes back. A stop this enrollment has not seen also runs [clearUnseen] for what has no capture time, and is
     * recorded after it, so a process death in between only clears again. A stop is unseen when its generation is
     * above the one seen, or when it began after the stop already kept: polls apply in the order they were sent
     * (pollParticipationStatus), so a lower generation means the server was restored without its continuity
     * checkpoint, and the phone takes the server's count. Both are server instants, so no phone clock is compared.
     * The enrollment response seeds the baseline before collection starts; an unknown baseline clears conservatively
     * on the first stop. Caller holds the research stop.
     */
    fun recordCaptureWindows(windows: List<CaptureWindow>, hardStop: HardStop?, clearUnseen: () -> Unit) {
        val published = hardStop?.generation ?: 0
        val seen = prefs.getLong(HARD_STOP_SEEN, UNSEEN_HARD_STOP)
        val kept = prefs.getLong(HARD_STOP_AT, Long.MIN_VALUE)
        val at = hardStop?.at?.toInstant()?.toEpochMilli()
        val later = at != null && at > kept
        val beganAfterTheKeptStop = later && kept != Long.MIN_VALUE
        checkLocalStoreWrite(prefs.edit().putStringSet(CAPTURE_WINDOWS, windows.mapTo(linkedSetOf()) {
            "${it.start.toInstant().toEpochMilli()}:${it.end?.toInstant()?.toEpochMilli() ?: ""}"
        }).commit()) { "Unable to commit capture windows" }
        if (published > 0 && (published > seen || beganAfterTheKeptStop)) clearUnseen()
        val consumed = prefs.edit().putLong(HARD_STOP_SEEN, published).remove(CAPTURE_WINDOWS_EPOCH)
        if (later) consumed.putLong(HARD_STOP_AT, checkNotNull(at))
        checkLocalStoreWrite(consumed.commit()) { "Unable to commit the hard stop" }
    }

    /**
     * [recordCaptureWindows] on this phone's wall clock: `[start, end)`, open-ended while a window lasts, and the time
     * before the latest hard stop, the one window that starts at [Long.MIN_VALUE].
     */
    fun captureWindows(): List<LongRange> {
        val stored = prefs.getStringSet(CAPTURE_WINDOWS, emptySet()).orEmpty()
        val hardStop = prefs.getLong(HARD_STOP_AT, Long.MIN_VALUE)
        if (stored.isEmpty() && hardStop == Long.MIN_VALUE) return emptyList()
        val clock = ServerClock.of(context)
        return stored.map { window ->
            val (start, end) = window.split(':')
            val phoneStart = clock.toPhone(Instant.ofEpochMilli(start.toLong()))
            if (end.isEmpty()) phoneStart..Long.MAX_VALUE
            else phoneStart until clock.toPhone(Instant.ofEpochMilli(end.toLong()))
        } + if (hardStop == Long.MIN_VALUE) emptyList() else listOf(Long.MIN_VALUE until clock.toPhone(Instant.ofEpochMilli(hardStop)))
    }

    internal fun queuedCaptureWindows(): QueueCaptureWindows {
        val clock = ServerClock.of(context)
        val windows = prefs.getStringSet(CAPTURE_WINDOWS, emptySet()).orEmpty().map {
            val (start, end) = it.split(':')
            if (end.isEmpty()) start.toLong()..Long.MAX_VALUE else start.toLong() until end.toLong()
        }
        // Windows are server instants: elapsed-clock bounds measured in the current epoch place a capture among them exactly.
        return QueueCaptureWindows(windows, prefs.getLong(HARD_STOP_AT, Long.MIN_VALUE),
            clock.toServer(0).toEpochMilli(), clock.previousFrames(), canReportPreviouslyHeldCaptures,
            clock.captureClockEpochNow())
    }

    // An older archive's phone timestamp cannot prove it belongs to the period after a hard stop.
    internal val canReportPreviouslyHeldCaptures: Boolean
        get() = !prefs.contains(HARD_STOP_AT) && !prefs.contains(SUSPENDED_AT) && !prefs.contains(SUSPENSIONS)

    /**
     * Records when each consent-gated module stops and resumes collecting (study disable, participant
     * hold), the per-module counterpart of [reconcileHaltSuspension]. Sources that read history
     * later (UsageStats) then apply the decision that held when each observation was captured, instead
     * of the decision at read time. Before a module first collects nothing is recorded: its floor, the
     * acceptance, already excludes everything earlier.
     */
    fun reconcileModuleCollection(collecting: Set<AndroidCollectionSource>, now: Long = System.currentTimeMillis(),
                                  elapsed: Long = SystemClock.elapsedRealtime()) {
        val ids = collecting.filter { it in CollectionStateMachine.ACK_GATED_MODULES }.map { it.id }.toSet()
        val was = prefs.getStringSet(COLLECTING, emptySet()).orEmpty()
        if (ids == was) return
        val editor = prefs.edit().putStringSet(COLLECTING, ids)
        val frame = clockFrame.observe()
        (was - ids).forEach { editor.openStop(STOPPED_AT + it, STOPPED_ELAPSED + it, now, elapsed, frame) }
        (ids - was).forEach { editor.closeStop(prefs, STOPPED_AT + it, STOPPED_ELAPSED + it, STOPS + it, now, elapsed, frame) }
        checkLocalStoreWrite(editor.commit()) { "Unable to commit module collection intervals" }
    }

    /** [suspendedIntervals] plus [module]'s own stopped intervals; a consent-gated module not collecting now is open-ended. */
    fun suspendedIntervals(module: AndroidCollectionSource, live: Boolean = false): List<LongRange> {
        // Live writes resolve server windows in the queue transaction, which can quarantine an uncertain clock.
        val pauses = if (live) localSuspensions() else suspendedIntervals
        if (module !in CollectionStateMachine.ACK_GATED_MODULES) return pauses
        val frame = clockFrame.observe()
        val stops = prefs.closedIntervals(STOPS + module.id, frame)
        val open = if (module.id in prefs.getStringSet(COLLECTING, emptySet()).orEmpty()) emptyList()
            else listOf(prefs.openedAt(STOPPED_AT + module.id, frame)..Long.MAX_VALUE)
        return pauses + stops + open
    }

    /**
     * Opens each module's capture epoch at the acceptance, the enrollment's first review included: nothing captured
     * before the participant accepted is collected (user ruling 2026-12-02). The boundary is the server's time at the
     * acceptance (deni's clock rule: the synced clock decides consent), taken from this boot's measurement when there is
     * one and otherwise placed by [resolveConsentBoundaries] once the status poll measures it; [now] is the phone's own
     * time, the boundary until then.
     */
    fun accepted(modules: Set<AndroidCollectionSource>, now: Long = System.currentTimeMillis(),
                 elapsed: Long = SystemClock.elapsedRealtime()) {
        val clock = ServerClock.of(context)
        val boot = clock.bootCount()
        val consentServer = clock.serverUpperBoundAt(elapsed, boot)
        val editor = prefs.edit()
        modules.filter { prefs.getLong("accepted_generation:${it.id}", -1) != generation(it) }.forEach {
            editor.putLong("floor:${it.id}", now).putLong(CONSENT_ELAPSED + it.id, elapsed).putInt(CONSENT_BOOT + it.id, boot)
                .putLong("accepted_generation:${it.id}", generation(it))
            if (consentServer == null) editor.remove(CONSENT_SERVER + it.id) else editor.putLong(CONSENT_SERVER + it.id, consentServer)
        }
        checkLocalStoreWrite(editor.commit()) { "Unable to commit consent epoch" }
    }

    /**
     * Under the stop, after the status poll measured the server's clock: places each acceptance still timed only on this
     * phone on the server's clock. A measurement from the acceptance's boot places it through elapsed time, exactly
     * across any wall-clock change; one from a later boot can only assume the wall clock did not move since, as the
     * phone-time boundary already does, and a phone time ahead of now proves it moved, so it stays as it is.
     */
    fun resolveConsentBoundaries(now: Long = System.currentTimeMillis()) {
        val clock = ServerClock.of(context)
        if (!clock.measured()) return
        val editor = prefs.edit()
        var resolved = false
        AndroidCollectionSource.values().filter { prefs.contains(CONSENT_ELAPSED + it.id) && !prefs.contains(CONSENT_SERVER + it.id) }
            .forEach { module ->
                val phone = prefs.getLong("floor:${module.id}", 0)
                val server = clock.serverUpperBoundAt(prefs.getLong(CONSENT_ELAPSED + module.id, -1),
                    prefs.getInt(CONSENT_BOOT + module.id, -1))
                    ?: phone.takeIf { it in 1..now }?.let { clock.toServer(it).toEpochMilli() }
                    ?: return@forEach
                editor.putLong(CONSENT_SERVER + module.id, server)
                resolved = true
            }
        if (resolved) checkLocalStoreWrite(editor.commit()) { "Unable to commit the consent boundary" }
    }

    /** Opens new module epochs for [owner]; each module's floor is its acceptance ([accepted]), set when it is accepted. */
    fun installEnrollment(owner: UploadServerEntity): Boolean {
        val key = enrollmentKey(owner)
        if (prefs.getString("installed_enrollment", null) == key) return false
        // Finish the previous owner's obligations before rotating epochs or installing identity.
        CollectionLoopCoordinator(context).replayPendingErasures()
        check(!hasPendingErasures()) { "Previous enrollment erasure must be retried before installation" }
        val modules = AndroidCollectionSource.values().toSet()
        val firstEnrollment = modules.all { generation(it) == 0L }
        val baseline = if (owner.reservationNonce != null && prefs.getString(ENROLLMENT_STOP_OWNER, null) == owner.reservationNonce)
            prefs.getLong(ENROLLMENT_STOP_GENERATION, UNSEEN_HARD_STOP) else UNSEEN_HARD_STOP
        erase(modules, durableIntent = false, now = if (firstEnrollment) 0 else System.currentTimeMillis(),
            installedEnrollment = key, hardStopGeneration = baseline)
        return true
    }

    /** Under the stop, before persisting the issued credential: process recovery must retain its response baseline. */
    fun recordEnrollmentHardStop(ownerNonce: String, generation: Long?) {
        checkLocalStoreWrite(prefs.edit().putString(ENROLLMENT_STOP_OWNER, ownerNonce)
            .putLong(ENROLLMENT_STOP_GENERATION, generation ?: UNSEEN_HARD_STOP).commit())
    }

    fun pendingOwner(module: AndroidCollectionSource): String? = prefs.getString("pending_owner:${module.id}", null)

    fun pendingState(module: AndroidCollectionSource): CollectionModuleState? =
        prefs.getString("pending_state:${module.id}", null)?.let { JsonSerializer.fromJson<CollectionModuleState>(it) }

    fun completed(module: AndroidCollectionSource) {
        val editor = prefs.edit().remove("pending_state:${module.id}").remove("pending_owner:${module.id}")
            .putStringSet("pending", (pending() - module).map { it.id }.toSet())
        checkLocalStoreWrite(editor.commit())
    }

    companion object {
        private const val SUSPENDED_AT = "suspended_at"
        private const val SUSPENDED_ELAPSED = "suspended_elapsed"
        private const val SUSPENSIONS = "suspensions"
        private const val CAPTURE_WINDOWS = "capture_windows"
        // Written by builds through 92; cleared when windows are recorded.
        private const val CAPTURE_WINDOWS_EPOCH = "capture_windows_clock_epoch"
        private const val HARD_STOP_AT = "hard_stop_at"
        private const val HARD_STOP_SEEN = "hard_stop_seen"
        private const val UNSEEN_HARD_STOP = -1L
        private const val ENROLLMENT_STOP_OWNER = "enrollment_stop_owner"
        private const val ENROLLMENT_STOP_GENERATION = "enrollment_stop_generation"
        private const val COLLECTING = "collecting"
        private const val STOPPED_AT = "stopped_at:"
        private const val STOPPED_ELAPSED = "stopped_elapsed:"
        private const val STOPS = "stops:"
        // The acceptance on the server's clock, and the elapsed instant and boot that place it before one is measured.
        private const val CONSENT_SERVER = "consent_server:"
        private const val CONSENT_ELAPSED = "consent_elapsed:"
        private const val CONSENT_BOOT = "consent_boot:"
        interface Observer { fun eraseResearchObservations() }
        private val observers = WeakHashMap<Observer, Set<AndroidCollectionSource>>()
        fun registerObserver(observer: Observer, modules: Set<AndroidCollectionSource>) {
            synchronized(observers) { observers[observer] = modules }
        }
        fun unregisterObserver(observer: Observer) { synchronized(observers) { observers.remove(observer) } }
        fun enrollmentKey(owner: UploadServerEntity): String = MessageDigest.getInstance("SHA-256")
            .digest(
                ("${owner.id}:${owner.createdAt}:${owner.enrollmentIssuedAtEpochMillis}:" +
                    "${owner.studyId}:${owner.participantId}:${owner.sourceRandomDeviceId}").toByteArray(Charsets.UTF_8),
            )
            .joinToString("") { "%02x".format(it) }
    }
}

// Suffix of an open stop's key: the clock frame it began in (UsageClockFrameTracker).
internal const val STOP_FRAME = ":frame"

private fun SharedPreferences.Editor.openStop(atKey: String, elapsedKey: String, now: Long, elapsed: Long,
                                              frame: UsageClockFrame) =
    putLong(atKey, now).putLong(elapsedKey, elapsed).putString(atKey + STOP_FRAME, "${frame.epoch}:${frame.shift}")

/**
 * Closes the stop [openStop] began and appends it to [intervalsKey], reading both from [stops]. The elapsed clock bounds the
 * stop in both wall-clock frames, so a clock set back (or forward) during it still excludes what was captured inside it.
 */
private fun SharedPreferences.Editor.closeStop(stops: SharedPreferences, atKey: String, elapsedKey: String, intervalsKey: String,
                                               now: Long, elapsed: Long, frame: UsageClockFrame) {
    val startedAt = stops.getLong(atKey, Long.MIN_VALUE)
    remove(atKey).remove(elapsedKey).remove(atKey + STOP_FRAME)
    if (startedAt == Long.MIN_VALUE) return
    // A backward correction D during a stop of length P excludes up to 2·min(D, P) of legitimate
    // data, split across both sides of the stop; wall-clock stamps cannot say which frame they came from.
    // A reboot during the stop resets elapsed time, leaving only [startedAt, now); if the clock was also
    // set back so that now < startedAt at resume, nothing is recorded.
    val stoppedFor = (elapsed - stops.getLong(elapsedKey, Long.MAX_VALUE)).coerceAtLeast(0)
    val closed = listOf(startedAt to maxOf(now, startedAt + stoppedFor), now - stoppedFor to now)
        .filter { (start, end) -> start < end }.map { (start, end) -> "$start:$end:${frame.epoch}:${frame.shift}" }
    putStringSet(intervalsKey, stops.getStringSet(intervalsKey, emptySet()).orEmpty() + closed)
}

/** `start:end`, then `epoch:shift` from builds that record the frame: moved by the steps since it closed. */
private fun SharedPreferences.closedIntervals(key: String, frame: UsageClockFrame): List<LongRange> =
    getStringSet(key, emptySet()).orEmpty().map {
        val parts = it.split(':').map(String::toLong)
        val moved = if (parts.size == 4 && parts[2] == frame.epoch) frame.shift - parts[3] else 0
        (parts[0] + moved) until (parts[1] + moved)
    }

/** When the open stop at [key] began, moved by the steps since; [Long.MIN_VALUE] when none was recorded. */
private fun SharedPreferences.openedAt(key: String, frame: UsageClockFrame): Long {
    val at = getLong(key, Long.MIN_VALUE)
    if (at == Long.MIN_VALUE) return at
    val recorded = getString(key + STOP_FRAME, null)?.split(':')?.map(String::toLong) ?: return at
    return if (recorded.size == 2 && recorded[0] == frame.epoch) at + frame.shift - recorded[1] else at
}
