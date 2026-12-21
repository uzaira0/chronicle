package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.collection.core.ObservationScope
import com.openlattice.chronicle.EnrolledWork
import com.openlattice.chronicle.utils.recoverLocalFailure
import com.openlattice.chronicle.services.notifications.restoreReminderAlarms
import com.openlattice.chronicle.services.notifications.DeviceUnlockMonitoringService
import com.openlattice.chronicle.collection.sink.SensorSampleWriter
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate.OwnerAdmission
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate.PrivacyOperation
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate.PrivacyOperationKind
import android.content.Context
import android.database.SQLException
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.appUsageServiceClass
import com.openlattice.chronicle.collection.usageLogSource
import com.openlattice.chronicle.collection.CollectionUploadEvidence
import com.openlattice.chronicle.collection.capability.DistributionModulePolicy
import com.openlattice.chronicle.collection.sink.UsageEventSink
import com.openlattice.chronicle.data.CaptureWindow
import com.openlattice.chronicle.data.HardStop
import com.openlattice.chronicle.data.PurgeCutoff
import com.openlattice.chronicle.services.upload.applySensorCutoff
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.preferences.EnrollmentSettings
import com.openlattice.chronicle.preferences.SecurePreferencesUnavailableException
import com.openlattice.chronicle.preferences.AppliedOperationalModules
import com.openlattice.chronicle.preferences.configuredStudyModuleEnabled
import com.openlattice.chronicle.security.CallDeadline
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.notifications.REMINDER_SCHEDULE_LOCK
import com.openlattice.chronicle.services.notifications.cancelReminderByRequestCode
import com.openlattice.chronicle.services.upload.ServerRelease
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.services.upload.isExpectedProvisionalEnrollmentServer
import com.openlattice.chronicle.services.upload.SilenceForm
import com.openlattice.chronicle.services.upload.migrateAccessLossEpisodes
import com.openlattice.chronicle.services.upload.recordForExpectedOwner
import com.openlattice.chronicle.services.usage.UsageOccurrenceIdentity
import com.openlattice.chronicle.services.withdrawal.WithdrawalState
import com.openlattice.chronicle.services.withdrawal.WithdrawalStateStore
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.LocalStoreRecoveryRequiredException
import com.openlattice.chronicle.storage.QUEUE_CAPTURE_VERSION_KEY
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.CaptureClockEvidence
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.time.ServerClock
import com.openlattice.chronicle.time.UsageClockFrameTracker
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** The queue of a module whose rows are captured when its observation is admitted. */
private val AndroidCollectionSource.snapshotQueue: UploadQueueTable?
    get() = when (this) {
        AndroidCollectionSource.BATTERY -> UploadQueueTable.BATTERY
        AndroidCollectionSource.CONNECTIVITY -> UploadQueueTable.CONNECTIVITY_STATE
        AndroidCollectionSource.DEVICE_SETTINGS -> UploadQueueTable.DEVICE_SETTINGS
        AndroidCollectionSource.DEVICE_LIFECYCLE -> UploadQueueTable.SYSTEM_EVENTS
        else -> null
    }

/**
 * Final persistence boundary shared by every research-data writer in the app process.
 *
 * Existing module gates decide whether a study requested a data type and whether the participant
 * accepted it. This boundary additionally proves that the one enrollment is still active and no
 * withdrawal has begun, immediately around the database mutation. Withdrawal closes the same
 * barrier under its write lock, eliminating the gate-check/insert race in framework callbacks.
 */
internal object ResearchPersistenceGate :
    ResearchReadBarrier,
    ResearchUsageGuards,
    ResearchStorageAdmission,
    ResearchAuthorizationStartup,
    ResearchOwnerAdmission,
    ResearchEnrollmentAdmission,
    ResearchParticipationTransitions {
    internal sealed interface OwnerAdmission {
        data class Admitted(val owner: UploadServerEntity) : OwnerAdmission
        data class Stopped(val owner: UploadServerEntity, val reason: ParticipationStatus) : OwnerAdmission
        enum class Refused : OwnerAdmission { NO_OWNER, ENROLLMENT_UNAVAILABLE, PERSISTENCE_CLOSED }
    }

    /** [cancelsAdmittedUploads]: the participant revoked permission, so in-flight uploads are cut off. */
    internal enum class PrivacyOperationKind(val cancelsAdmittedUploads: Boolean = false) {
        LOCAL_STORE, WITHDRAWAL(true), PARTICIPANT_DECISION(true), MODULE_DISCARD(true), ERASURE_REPLAY, SETTINGS_APPLY
    }
    internal data class PrivacyOperation(val kind: PrivacyOperationKind, val identity: String = "", val ownerKey: String? = null)

    /** Local retry has no network constraint and needs no admitted callback. */
    fun initializeAsync(context: Context) {
        authorizationContext = context.applicationContext
        if (!initializationQueued.compareAndSet(false, true)) return
        val epoch = initializationEpoch.get()
        executeAsync { retryInitialization(context.applicationContext, epoch) }
    }

    private fun retryInitialization(context: Context, epoch: Long) {
        if (epoch != initializationEpoch.get()) return
        recoverLocalFailure({
            initialize(context)
            if (EnrollmentSettings(context).isEnrolledOrThrow()) {
                // Process start (also after Android revoked exact alarms, which kills the process and
                // cancels its alarms): re-arm the cached reminders locally, before any network refresh.
                restoreReminderAlarms(context)
                EnrolledWork.reconcile(context, repairClock = true)
            } else {
                EnrolledWork.repairWorkAfterClockChange(context)
            }
            if (epoch == initializationEpoch.get()) {
                initializationAttempt = 0
                initializationQueued.set(false)
                initializationRetry = null
            }
        }) { error ->
            if (epoch != initializationEpoch.get()) return
            Log.e(TAG, "Research authorization initialization will retry locally", error)
            val delay = (250L shl initializationAttempt.coerceAtMost(7)).coerceAtMost(30_000L)
            initializationAttempt++
            initializationRetry = replayWorker.schedule({ onAuthorizationWorker.set(true); retryInitialization(context, epoch) },
                delay, TimeUnit.MILLISECONDS)
        }
    }

    internal fun enqueueErasureReplay(context: Context) {
        if (!replayQueued.compareAndSet(false, true)) return
        executeAsync {
            try {
                recoverLocalFailure({ CollectionLoopCoordinator(context).replayPendingErasures() }) {
                    Log.e(TAG, "Research erasure replay will retry", it)
                }
            } finally {
                replayQueued.set(false)
            }
        }
    }

    /**
     * Direct-writer convenience that does not invoke [persist] when either gate is closed. Direct
     * writers run in receivers and callbacks with no retry, so a failed write is caught (never
     * crashes the app) and its request records are counted as LOCAL_WRITE_FAILED.
     */
    internal fun persistIfCollecting(
        context: Context,
        request: ResearchWriteRequest,
        persist: () -> Unit,
    ): Boolean = persistCounted(context, request, persist)

    fun persistIfActive(context: Context, records: Int = 1,
                        expectedOwner: UploadServerEntity? = captureOwner(context), persist: () -> Unit): Boolean =
        persistCounted(context, ResearchWriteRequest(
            moduleId = null, records = records, expectedOwner = expectedOwner, onRefused = {}), persist)

    private fun persistCounted(
        context: Context,
        request: ResearchWriteRequest,
        persist: () -> Unit,
    ): Boolean {
        val owner = request.expectedOwner ?: return false
        val appContext = context.applicationContext
        var persisted = false
        runCatching {
            barrier.persistIf(
                allowed = {
                    isSameActiveOwner(appContext, owner) && StorageAdmission.allowed(appContext) &&
                        (request.moduleId == null || request.moduleId in admittedOrigins.get().orEmpty() ||
                            CollectionLoopStore.of(appContext).collects(request.moduleId))
                },
                persist = {
                    persistWithSettingsEvidence(appContext, persist)
                    persisted = true
                },
                onRefused = {
                    if (request.records > 0 && isSameActiveOwner(appContext, owner)) {
                        runCatching { request.onRefused(request.records) }
                            .onFailure { Log.e(TAG, "Unable to record refused research write", it) }
                    }
                },
            )
        }.onFailure { error ->
            if (error !is Exception) throw error
            // The outer transaction must roll back before its caller records the loss.
            if (runCatching { ChronicleDb.getInstance(appContext).inTransaction() }.getOrDefault(false)) throw error
            Log.e(TAG, "Research write admission failed", error)
            recordForExpectedOwner(appContext, owner, LocalUploadModuleFamily.LOCAL_STORE,
                LocalOperationalIssue.LOCAL_WRITE_FAILED, request.records)
        }
        return persisted
    }

    /** Enrolled on this device and not withdrawn, whatever the server-side participation status. */
    fun isEnrolledIgnoringStatus(context: Context): Boolean = recoverLocalFailure({
        isActiveEnrollmentOrThrow(context.applicationContext, request = EnrollmentAdmissionRequest.ANY_PARTICIPATION_STATUS)
    }) { error ->
        Log.e(TAG, "Enrollment check failed", error)
        false
    }

    /** Fail-closed one-active-study predicate shared by callbacks and participant controls. */
    fun isActiveEnrollment(context: Context): Boolean = recoverLocalFailure({
        isActiveEnrollmentOrThrow(context.applicationContext)
    }) { error ->
        Log.e(TAG, "Active-enrollment check failed", error)
        false
    }

    /** Every mutation and publication uses the worker, including lifecycle callers on MAIN. */
    fun stop(stopAction: () -> Unit) = stop(null, stopAction = stopAction)

    /** [resolved] reports, from durable state, that a failed [operation]'s requested outcome now holds. */
    internal fun stop(operation: PrivacyOperation?, completed: () -> Boolean = { true },
                      resolved: (() -> Boolean)? = null, stopAction: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            executeAsync {
                runCatching { stop(operation, completed, resolved, stopAction) }.onFailure {
                    if (it !is Exception) throw it
                    Log.e(TAG, "Queued research mutation failed", it)
                }
            }
            return
        }
        barrier.checkCanStop()
        if (onAuthorizationWorker.get() != true) {
            try {
                replayWorker.submit {
                    onAuthorizationWorker.set(true)
                    stop(operation, completed, resolved, stopAction)
                }.get()
            } catch (error: ExecutionException) {
                throw error.cause ?: error
            }
            return
        }
        barrier.stop(operation?.kind?.cancelsAdmittedUploads == true) {
            mutate(operation, completed, resolved, stopAction)
        }
    }
}

private fun mutate(operation: PrivacyOperation?, completed: () -> Boolean, resolved: (() -> Boolean)?,
                   stopAction: () -> Unit) {
    if ((stopDepth.get() ?: 0) == 0) attributedFailure.remove()
    val previous = operationStack.get()
    val tagged = operation?.takeIf { it.kind != PrivacyOperationKind.LOCAL_STORE }
    val effective = tagged ?: previous
    operationStack.set(effective)
    stopDepth.set((stopDepth.get() ?: 0) + 1)
    try {
        runCatching {
            stopAction()
            finishMutation(tagged, completed)
        }.onFailure { error ->
            if (error is Exception && ResearchPersistenceGate.isStorageFailure(error) && attributedFailure.get() !== error) {
                failedOperations.add(effective ?: untaggedFailure)
                if (effective != null && effective == tagged && resolved != null) failureResolvers[effective] = resolved
                attributedFailure.set(error)
                authorization = authorization.copy(accepted = emptySet(), admission = OwnerAdmission.Refused.PERSISTENCE_CLOSED)
            }
        }.getOrThrow()
    } finally {
        stopDepth.set((stopDepth.get() ?: 1) - 1)
        operationStack.set(previous)
    }
}

private fun finishMutation(tagged: PrivacyOperation?, completed: () -> Boolean) {
    if (stopDepth.get() == 1) authorizationContext?.let {
        // After every mutation, under the write side: a hard stop clears what is queued before any
        // upload can be admitted again, including after a process death between mark and clear.
        CollectionHardStop.enforce(it)
        publishAuthorization(it)
    }
    if (completed()) {
        if (tagged != null) { failedOperations.remove(tagged); failureResolvers.remove(tagged) }
        if (stopDepth.get() == 1) failedOperations.remove(untaggedFailure)
    }
    if (stopDepth.get() == 1) failureResolvers.entries.removeIf { (failed, check) ->
        runCatching(check).getOrDefault(false).also { if (it) failedOperations.remove(failed) }
    }
}

internal sealed interface ResearchReadBarrier {
    fun currentOwnerKey(): String? = authorization.ownerKey

    fun currentSettingsVersion(): Int? = authorization.settingsVersion

    fun canStopOnCurrentThread(): Boolean = runCatching { barrier.checkCanStop() }.isSuccess

    /** See [ResearchPersistenceBarrier.withReadLease]; the direct-boot drain holds its buffer lock inside it. */
    fun <T> withReadLease(block: () -> T): T {
        lateinit var cancelCalls: () -> Unit
        return CallDeadline.cancellable(CallDeadline.INTERACTIVE_TIMEOUT_MS, { cancelCalls = it }) {
            barrier.withReadLease(cancelCalls, block)
        }
    }
}

internal sealed interface ResearchObservationGuards {
    /** Sink guard: write failures propagate so the sink returns Failed and its batch is retried. */
    fun guard(context: Context): CollectionPersistenceGuard {
        val appContext = context.applicationContext
        return sinkGuard(appContext, null)
    }

    /** Final combined active-enrollment + module-consent check for a fixed-module sink. */
    fun guard(context: Context, moduleId: AndroidCollectionSource): CollectionPersistenceGuard {
        val appContext = context.applicationContext
        return sinkGuard(appContext, moduleId)
    }

    /** Immutable capture; callbacks read only the published snapshot, never Room or the gate. */
    fun captureObservation(context: Context, moduleId: AndroidCollectionSource?,
                           queue: UploadQueueTable? = moduleId?.snapshotQueue): CollectionPersistenceGuard {
        authorizationContext = context.applicationContext
        val snapshot = authorization
        return ObservationToken(context.applicationContext, moduleId, snapshot.ownerKey,
            if (moduleId == null) snapshot.totalGeneration else snapshot.generations[moduleId] ?: -1,
            !persistenceFailureClosed && snapshot.active && (moduleId == null || moduleId in snapshot.accepted), snapshot.settingsVersion, queue)
    }

    /**
     * [captureObservation] for a non-choice module (QUESTIONNAIRE). Such a module never gets a
     * consent decision, so it is never in [AuthorizationSnapshot.accepted]; the captured
     * enrollment's authenticated manifest is its authority instead. Owner, generation and
     * erasure-fence checks are the same token checks every other observation uses.
     */
    fun captureStudyEnabledObservation(context: Context, moduleId: AndroidCollectionSource): CollectionPersistenceGuard {
        require(moduleId !in CollectionStateMachine.ACK_GATED_MODULES) { "${moduleId.id} is consent-gated" }
        authorizationContext = context.applicationContext
        val snapshot = authorization
        val owner = snapshot.owner
        val studyEnabled = owner != null && runCatching {
            configuredStudyModuleEnabled(owner, UUID.fromString(owner.studyId), owner.participantId, moduleId,
                appliedOperationalModules = AppliedOperationalModules.load(context, owner))
        }.getOrDefault(false)
        return ObservationToken(context.applicationContext, moduleId, snapshot.ownerKey,
            snapshot.generations[moduleId] ?: -1, !persistenceFailureClosed && snapshot.active && studyEnabled, snapshot.settingsVersion)
    }

    /** A DE registration already accepted these RAM entries; HOLD does not revoke its epoch. */
    fun guardForRetainedRegistration(context: Context, module: AndroidCollectionSource, stamp: String?,
                                             settingsVersion: Int? = null): CollectionPersistenceGuard {
        val current = authorization
        val generation = current.generations[module] ?: -1L
        val matches = current.ownerKey != null && stamp == "${current.ownerKey}:$generation"
        return ObservationToken(context.applicationContext, module, current.ownerKey, generation, matches, settingsVersion)
    }

    fun guardForRegistration(context: Context, module: AndroidCollectionSource, stamp: String?): CollectionPersistenceGuard {
        if (stamp == null || observationScope(context, module)?.key != stamp) {
            return object : CollectionPersistenceGuard {
                override fun persist(persist: () -> Unit): Boolean = false
                override fun isCurrent(): Boolean = false
            }
        }
        return captureObservation(context, module)
    }

    /**
     * Shared source scope; floors survive erasure even after a checkpoint is removed. The floor and the suspended
     * intervals are read from the fence on each call, which places them on the phone's clock as it is now: a copy kept
     * from the last publication stays where the clock was then (4 Dec: two hours behind after a manual step).
     */
    fun observationScope(context: Context, module: AndroidCollectionSource, live: Boolean = false): ObservationScope? {
        authorizationContext = context.applicationContext
        val snapshot = authorization
        val key = snapshot.ownerKey ?: return null
        if (!snapshot.active || persistenceFailureClosed) return null
        val generation = snapshot.generations[module] ?: return null
        val fence = ResearchErasureFence(context)
        return ObservationScope("$key:$generation", fence.floor(module), fence.suspendedIntervals(module, live))
    }
}

internal sealed interface ResearchUsageGuards : ResearchObservationGuards {
    /**
     * The App Usage writer of `dataQueue`. Inside insertion's read lease each row is kept only when its usage-log type
     * belongs to App Usage (contract section 2, [usageLogSource]) and the capture scope does not suspend its time; the
     * row keeps the service class on types 19/20 only and no user label. Rows of the other owners (System Events,
     * Settings History, Notifications, In-App Sections) are written to their own queues by [routeUsageRows] before
     * this writer sees the rest.
     */
    fun usageSink(context: Context): UsageEventSink = ResearchPersistenceGate.withReadLease {
        val usage = captureObservation(context, AndroidCollectionSource.USAGE_EVENTS)
        UsageEventSink(
            ChronicleDb.getInstance(context).queueEntryData(), persistenceGuard = usage,
            prepareEntries = { entries ->
                val scope = usageScopeForWrite(context)
                val originalChronicle = StudyPhoneSettings.originalChronicle(context)
                entries.mapNotNull { entry ->
                    val samples = JsonSerializer.deserializeQueueEntry(entry.data).mapNotNull project@{ sample ->
                        if (sample is ExtractedUsageEvent) {
                            val time = sample.timestamp.toInstant().toEpochMilli()
                            if (scope.suspends(time) ||
                                !admitsUsageEvent(sample.eventType, time, emptyMap(), originalChronicle)) {
                                return@project null
                            }
                            sample.asAppUsageRow(originalChronicle)
                        } else sample
                    }
                    if (samples.isEmpty()) null else QueueEntry(entry.writeTimestamp, entry.id,
                        JsonSerializer.serializeQueueEntry(samples))
                }
            },
        )
    }

    /** The scopes of every data type a usage-log read can feed, App Usage included, read inside the write lease. */
    fun usageOwnerScopes(context: Context): Map<AndroidCollectionSource, ObservationScope?> =
        usageLogReaders.associateWith { module ->
            if (DistributionModulePolicy.supports(module)) observationScope(context, module) else null
        }

    /**
     * The usage-log read's scope: App Usage's key (the poll cursor and occurrence identities stay keyed by it) with the
     * times at least one collecting reader ([usageLogReaders]) admits, so the poll runs while any of them is on and not
     * only App Usage. Each row is still kept only where its own type admits it ([routeUsageRows], [usageSink]).
     * Null when no reader collects or admission is closed.
     */
    fun usageReaderScope(context: Context): ObservationScope? {
        val key = observationScope(context, AndroidCollectionSource.USAGE_EVENTS)?.key ?: return null
        val accepted = authorization.accepted
        val scopes = usageLogReaders.filter { it in accepted && DistributionModulePolicy.supports(it) }
            .mapNotNull { observationScope(context, it) }
        return readerScope(key, scopes)
    }

    /** [usageReaderScope] inside the write lease; a closed scope aborts the usage checkpoint. */
    fun usageReaderScopeForWrite(context: Context): ObservationScope =
        usageReaderScope(context) ?: throw IOException("Usage-log reader scope closed during persistence")

    /** Recovery can close admission during a write lease. A missing scope must abort the usage checkpoint. */
    fun usageScopeForWrite(context: Context): ObservationScope =
        observationScope(context, AndroidCollectionSource.USAGE_EVENTS)
            ?: throw IOException("Usage capture scope closed during persistence")
}

/** The data types other than App Usage that own usage-log rows (contract section 2), plus In-App Sections. */
internal val usageEventSources = listOf(
    AndroidCollectionSource.DEVICE_LIFECYCLE, AndroidCollectionSource.DEVICE_SETTINGS,
    AndroidCollectionSource.NOTIFICATIONS, AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS,
)

/** Every data type whose rows come from Android's usage log: App Usage and [usageEventSources]. */
internal val usageLogReaders = listOf(AndroidCollectionSource.USAGE_EVENTS) + usageEventSources

/**
 * One scope over [scopes] under [key]: the earliest floor, and suspended only where every scope refuses the time (its
 * own suspension, or before its own floor). Null when [scopes] is empty.
 */
internal fun readerScope(key: String, scopes: List<ObservationScope>): ObservationScope? {
    if (scopes.isEmpty()) return null
    val floor = scopes.minOf { it.floorMillis }
    val refused = scopes.map { scope ->
        scope.suspended + listOfNotNull((Long.MIN_VALUE until scope.floorMillis).takeIf { scope.floorMillis > floor })
    }
    return ObservationScope(key, floor, refused.reduce(::intersectRanges))
}

private fun intersectRanges(a: List<LongRange>, b: List<LongRange>): List<LongRange> =
    a.flatMap { x -> b.mapNotNull { y -> (maxOf(x.first, y.first)..minOf(x.last, y.last)).takeUnless(LongRange::isEmpty) } }

/**
 * Whether a usage-log row of [type] captured at [at] is stored: App Usage rows always (the capture scope decides
 * them), rows of another owner only where that owner's scope admits the time, unknown types never.
 */
internal fun admitsUsageEvent(
    type: Int,
    at: Long,
    scopes: Map<AndroidCollectionSource, ObservationScope?>,
    originalChronicle: Boolean = false,
): Boolean {
    val source = usageLogSource(type, originalChronicle) ?: return false
    if (source == AndroidCollectionSource.USAGE_EVENTS) return true
    return scopes[source]?.admits(at) == true
}

/** An App Usage row as it is queued: the service class on 19/20 only, no activity class, no user label. */
internal fun ExtractedUsageEvent.asAppUsageRow(originalChronicle: Boolean = false): ExtractedUsageEvent = copy(
    activityClass = appUsageServiceClass(eventType, activityClass, originalChronicle),
    user = "",
    standbyBucket = standbyBucket.takeIf { eventType == 11 && !originalChronicle },
    configurationChanges = null,
)

internal sealed interface ResearchStorageAdmission {
    /** Nonblocking failure boundary; called from MAIN as well as worker error handlers. */
    fun closeForPersistenceFailure() {
        failedOperations.add(untaggedFailure)
    }

    fun isStorageFailure(error: Throwable): Boolean = generateSequence(error) { it.cause }.any {
        it is SQLException || it is IOException ||
            it is LocalStoreRecoveryRequiredException ||
            it is SecurePreferencesUnavailableException
    }

    fun collectsNow(context: Context, module: AndroidCollectionSource): Boolean {
        authorizationContext = context.applicationContext
        val current = authorization
        return !persistenceFailureClosed && current.active && module in current.accepted
    }
}

internal sealed interface ResearchAuthorizationStartup {
    /** Verified local-store recovery also resets admission before the next snapshot is published. */
    fun resetAfterLocalStoreRecovery() {
        failedOperations.clear()
        failureResolvers.clear()
        initializationEpoch.incrementAndGet()
        initializationRetry?.cancel(false)
        initializationRetry = null
        initializationQueued.set(false)
        initializationAttempt = 0
    }

    fun executeAsync(operation: () -> Unit) {
        replayWorker.execute { onAuthorizationWorker.set(true); operation() }
    }

    fun isOnAuthorizationWorker(): Boolean = onAuthorizationWorker.get() == true

    /**
     * Off-main callers woken in a cold process (e.g. an alarm) wait, bounded, for the first
     * initialization attempt to publish authorization before capturing an owner. Returns at once
     * when an owner is already published; never waits on the authorization worker itself.
     *
     * Returns false when authorization is still unsettled at the deadline (the attempt is queued,
     * running or retrying): the published snapshot cannot yet say whether an enrollment owns this
     * process, so the caller must keep its work for [retryInitialization], not drop it.
     */
    fun awaitAuthorization(context: Context, timeoutMs: Long): Boolean {
        check(Looper.myLooper() != Looper.getMainLooper()) { "awaitAuthorization blocks" }
        if (authorization.owner != null || isOnAuthorizationWorker()) return true
        ResearchPersistenceGate.initializeAsync(context)
        // FIFO single worker: this marker runs after the queued initialization attempt.
        val drained = runCatching { replayWorker.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS) }
            .onFailure { Log.w(TAG, "Enrollment admission not published before the reminder deadline", it) }
            .isSuccess
        return authorization.owner != null || (drained && !initializationQueued.get())
    }

    fun initialize(context: Context, persistenceBarrier: ResearchPersistenceBarrier? = null) {
        if (persistenceBarrier != null) barrier = persistenceBarrier
        authorizationContext = context.applicationContext
        ResearchPersistenceGate.stop {
            migrateAccessLossEpisodes(context)
            SilenceForm.migrate(context)
            CollectionLoopCoordinator(context).replayPendingErasures()
        }
    }
}

internal sealed interface ResearchOwnerAdmission {
    /** Reads external providers without a lease, but binds their final writes to this enrollment. */
    fun <T> collectForCurrentOwner(context: Context, operation: () -> T): T? {
        val owner = captureOwner(context) ?: return null
        val previous = collectingOwner.get()
        collectingOwner.set(previous ?: owner)
        try {
            return operation()
        } finally {
            if (previous == null) collectingOwner.remove() else collectingOwner.set(previous)
        }
    }

    /** Lifecycle reads use the immutable publication; authoritative reconciliation is queued. */
    fun isEnrolledSnapshot(studyId: UUID, participantId: String): Boolean {
        val snapshot = authorization
        return snapshot.enrolled && snapshot.owner?.studyId == studyId.toString() &&
            snapshot.owner.participantId == participantId
    }

    /** Keeps both the admission decision and any outbound observation inside the stop barrier. */
    fun <T> withOwnerAdmission(context: Context, operation: (OwnerAdmission) -> T): T = ResearchPersistenceGate.withReadLease {
        operation(ownerAdmission(context, OwnerVerification.CURRENT))
    }

    /** Captured before a non-replayable sample is submitted; callbacks only read the publication. */
    fun captureOwner(context: Context): UploadServerEntity? =
        (ownerAdmission(context, OwnerVerification.SNAPSHOT) as? OwnerAdmission.Admitted)?.owner

    fun isSameEnrolledOwner(context: Context, expected: UploadServerEntity): Boolean {
        return isActiveEnrollmentOrThrow(context, request = EnrollmentAdmissionRequest.ANY_PARTICIPATION_STATUS) &&
            isSameEnrollment(context, expected)
    }

    fun <T : Any> runIfExpectedOwner(context: Context, expectedOwner: UploadServerEntity,
                                     operation: () -> T): T? {
        return runOperation(context, { isSameActiveOwner(it, expectedOwner) }, operation)
    }
}

internal sealed interface ResearchEnrollmentAdmission {
    /**
     * Runs one complete outbound research-data operation under the same read lease as a local
     * write. A withdrawal or policy stop takes the write side, so once that stop returns no
     * previously admitted network operation can still submit data. Exceptions propagate to the
     * worker so retry/failure behavior is preserved.
     */
    fun <T : Any> runIfActive(context: Context, operation: () -> T): T? {
        return runOperation(context, { isActiveEnrollmentOrThrow(it) }, operation)
    }

    /**
     * Drain authorized queues after pause/completion. The durable hard-stop mark (withdrawal, Mark not enrolled,
     * a standing required decline) refuses every upload, whatever is still queued.
     */
    fun <T : Any> runIfEnrolled(context: Context, operation: () -> T): T? =
        runOperation(context, ::canDrainEnrolledQueues, operation)

    fun canReadHeldCaptures(context: Context, owner: UploadServerEntity): Boolean =
        canDrainEnrolledQueues(context) && isSameEnrollment(context, owner)

    /** Consent reports remain available to resolve a collection halt. */
    fun <T : Any> runIfEnrollmentConfigured(context: Context, operation: () -> T): T? =
        runOperation(context, { isActiveEnrollmentOrThrow(it, request = EnrollmentAdmissionRequest.ANY_PARTICIPATION_STATUS) }, operation)

    /**
     * Initial enrollment acknowledgment lease. Setup is not complete yet, so [runIfActive]
     * intentionally rejects it; this narrower lease instead binds the exact issued row owner,
     * immutable enrollment identity, canonical origin, and credential while sharing withdrawal's
     * read/write barrier. Once withdrawal or row ownership changes, it admits neither HTTP nor a
     * retry-queue mutation.
     */
    fun <T : Any> runIfExpectedEnrollment(
        context: Context,
        expected: UploadServerEntity,
        operation: () -> T,
    ): T? {
        return runOperation(context, { appContext ->
            !persistenceFailureClosed && !ResearchErasureFence(appContext).hasPendingErasures() &&
                EnrollmentSettings(appContext).getParticipationStatus() == ParticipationStatus.ENROLLED &&
                WithdrawalStateStore(appContext).state() == WithdrawalState.NONE &&
                isExpectedProvisionalEnrollmentServer(
                    ChronicleDb.getInstance(appContext).uploadServerDao().getConfiguredServer(), expected,
                )
        }, operation)
    }
}

internal sealed interface ResearchParticipationTransitions {
    /**
     * Applies a status poll response (pollParticipationStatus is the one caller). [windows] are the server's capture
     * windows, which a status never comes without: queued rows captured inside one are dropped here, under the stop,
     * so no upload can send them afterwards. [hardStop] is the latest Mark not enrolled or withdrawal: rows captured
     * before it are dropped the same way, and one this enrollment has not seen also clears what has no capture time
     * ([ResearchErasureFence.recordCaptureWindows]). False when the generation or the owner changed since the poll was sent:
     * nothing was applied.
     */
    fun applyParticipationStatus(context: Context, expected: UploadServerEntity, responseGeneration: Long,
                                 status: ParticipationStatus, windows: List<CaptureWindow>, hardStop: HardStop? = null,
                                 purgeCutoff: PurgeCutoff? = null): Boolean {
        var applied = false
        var wasHardStopped = false
        // Flush samples accepted before a stop while their enrollment is still active.
        if (status != ParticipationStatus.ENROLLED) SensorSampleWriter.flushRuntimes()
        ResearchPersistenceGate.stop {
            val fence = ResearchErasureFence(context)
            // Any status: a paused device must still accept the server's ENROLLED to resume.
            if (!ResearchPersistenceGate.isSameEnrolledOwner(context, expected) || fence.settingsGeneration() != responseGeneration) return@stop
            wasHardStopped = CollectionHardStop.applies(context)
            val settings = EnrollmentSettings(context)
            val previous = settings.getParticipationStatus()
            // The durable mark gates uploads even if the process dies before counting and clearing.
            // Also finish any prior stop before accepting a same-enrollment resume.
            if (status == ParticipationStatus.NOT_ENROLLED) settings.setParticipationStatus(status)
            if (wasHardStopped || status == ParticipationStatus.NOT_ENROLLED) CollectionHardStop.clearResumable(context)
            val retainsCaptures = status == ParticipationStatus.ENROLLED || status == ParticipationStatus.PAUSED ||
                status == ParticipationStatus.COLLECTION_COMPLETED
            applyPublishedWindows(context, fence, windows, hardStop, expected.takeIf { retainsCaptures })
            if (retainsCaptures) {
                ChronicleDb.getInstance(context).applySensorCutoff(expected, purgeCutoff, ServerClock.of(context))
            }
            // The poll just measured the server's clock: an acceptance timed only on this phone gets its server time.
            fence.resolveConsentBoundaries()
            // A server release this enrollment has not seen gets one more look at the rows the last one refused.
            ServerRelease.lastSeen(expected.url)?.let { release ->
                ServerRelease.resendRefusedRows(context, ChronicleDb.getInstance(context), fence.queuedCaptureWindows(),
                    expected, release)
            }
            updateParticipationServices(context, settings, previous, status, fence)
            applied = true
        }
        // A re-enrollment after Mark not enrolled schedules what the hard stop cancelled.
        if (applied) CollectionHardStop.resumeWorkIfLifted(context, wasHardStopped)
        return applied
    }

    private fun updateParticipationServices(
        context: Context, settings: EnrollmentSettings, previous: ParticipationStatus?, status: ParticipationStatus,
        fence: ResearchErasureFence,
    ) {
        val changed = previous != status
        if (status != ParticipationStatus.NOT_ENROLLED) settings.setParticipationStatus(status)
        if (status != ParticipationStatus.ENROLLED) {
            synchronized(REMINDER_SCHEDULE_LOCK) {
                settings.getMobileReminderRequestCodes().forEach {
                    cancelReminderByRequestCode(context, it)
                }
            }
        }
        if (changed) fence.settingsChanged()
        CollectionLoopCoordinator(context).collectorRuntime.updateSensorService()
        // The monitor's one owner on a status change: a status it does not survive stops it, and ENROLLED or PAUSED after
        // one starts it again, or marks it deferred until Chronicle is opened (Android 12+ refuses a background start).
        if (participationRetainsServices(status) != participationRetainsServices(previous)) {
            DeviceUnlockMonitoringService.reconcile(context)
        }
        if (changed && status == ParticipationStatus.ENROLLED) {
            EnrolledWork.refreshSensorAvailability(context)
        }
    }

    /** Stores the windows alone, before the last usage poll of an enrollment that is stopping. */
    fun applyCaptureWindows(context: Context, expected: UploadServerEntity, responseGeneration: Long,
                                     windows: List<CaptureWindow>, hardStop: HardStop?,
                                     purgeCutoff: PurgeCutoff? = null): Boolean {
        var applied = false
        ResearchPersistenceGate.stop {
            val fence = ResearchErasureFence(context)
            if (!ResearchPersistenceGate.isSameEnrolledOwner(context, expected) || fence.settingsGeneration() != responseGeneration) return@stop
            applyPublishedWindows(context, fence, windows, hardStop, expected)
            ChronicleDb.getInstance(context).applySensorCutoff(expected, purgeCutoff, ServerClock.of(context))
            applied = true
        }
        return applied
    }

    fun <T> enrollmentMutation(context: Context, operation: () -> T): T {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "Result-bearing enrollment mutations require a background caller"
        }
        authorizationContext = context.applicationContext
        var result: T? = null
        ResearchPersistenceGate.stop { result = operation() }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    fun enrollmentUpdate(context: Context, operation: () -> Unit) {
        authorizationContext = context.applicationContext
        ResearchPersistenceGate.stop(stopAction = operation)
    }

    fun setServerEnabled(context: Context, serverId: Long, enabled: Boolean): Int {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            ResearchPersistenceGate.executeAsync { setServerEnabled(context.applicationContext, serverId, enabled) }
            return 0
        }
        authorizationContext = context.applicationContext
        var changed = 0
        ResearchPersistenceGate.stop(null, completed = { changed == 1 }) {
            changed = ChronicleDb.getInstance(context).uploadServerDao().setEnabled(serverId, enabled)
        }
        CollectionLoopCoordinator(context).collectorRuntime.refreshCollectorAdmission()
        return changed
    }
}

private val capturedObservation = ThreadLocal<ObservationToken?>()
private val admittedOrigins = ThreadLocal<Set<AndroidCollectionSource>>()
private const val TAG = "ResearchPersistenceGate"
@Volatile private var barrier = ResearchPersistenceBarrier()
private val collectingOwner = ThreadLocal<UploadServerEntity?>()

private fun collectionOwnerIsCurrent(context: Context): Boolean {
    val expected = collectingOwner.get() ?: return true
    return isSameEnrollment(context, expected)
}
private val failedOperations: MutableSet<PrivacyOperation> = Collections.newSetFromMap(
    ConcurrentHashMap<PrivacyOperation, Boolean>())
private val untaggedFailure = PrivacyOperation(PrivacyOperationKind.LOCAL_STORE)
// A failed operation whose durable outcome is later reached by another path (e.g. erasure replay).
private val failureResolvers = ConcurrentHashMap<PrivacyOperation, () -> Boolean>()
private val persistenceFailureClosed: Boolean get() = failedOperations.any { it.ownerKey == null || it.ownerKey == authorization.ownerKey }
private val operationStack = ThreadLocal<PrivacyOperation?>()
private val attributedFailure = ThreadLocal<Throwable?>()
private val stopDepth = ThreadLocal.withInitial { 0 }

private fun sinkGuard(context: Context, moduleId: AndroidCollectionSource?): CollectionPersistenceGuard =
    object : CollectionPersistenceGuard {
        override fun persist(persist: () -> Unit): Boolean =
            persistResult(persist) == CollectionPersistenceResult.PERSISTED

        override fun persistResult(persist: () -> Unit): CollectionPersistenceResult =
            persistGuarded(context, moduleId, persist)

        override fun capture(): CollectionPersistenceGuard = ResearchPersistenceGate.captureObservation(context, moduleId)

        override fun <T> outsideCaptureWindows(rows: List<T>, capturedAt: (T) -> Long?): List<T> =
            capturedOutsideWindows(context, rows, capturedAt)
    }

/**
 * The write-time half of the capture-window rule. Callers are inside a persist, so they hold the read lease, which
 * excludes the stop that records windows and drops what is queued inside them ([applyPublishedWindows]): a row the
 * hold owner erases is refused here, and the write transaction settles the rest ([settleNewCaptures]).
 */
private fun <T> capturedOutsideWindows(context: Context, rows: List<T>, capturedAt: (T) -> Long?): List<T> {
    val windows = ResearchErasureFence(context).queuedCaptureWindows()
    if (windows.empty) return rows
    // Without a measurement in this boot nothing is erased; sensors carry clock bounds the transaction reads.
    val queuedBy = ServerClock.of(context).serverUpperBoundNow() ?: return rows
    val snapshot = capturedObservation.get()?.snapshotCapture?.second
    return rows.filterNot { row ->
        row !is SensorSampleEntry &&
            capturedAt(row)?.let { windows.decide(it, queuedBy, windows.snapshotFor(it, snapshot)) } == WindowDecision.ERASE
    }
}

@Volatile private var authorization = AuthorizationSnapshot()
@Volatile private var authorizationContext: Context? = null
private val replayWorker = Executors.newSingleThreadScheduledExecutor { task ->
    Thread(task, "research-authorization").apply { isDaemon = true }
}
private val replayQueued = AtomicBoolean(false)

/** Process start/unlock entry: all authoritative reads and replay run on this worker. */
private val initializationQueued = AtomicBoolean(false)
private var initializationAttempt = 0
private val initializationEpoch = AtomicLong()
@Volatile private var initializationRetry: ScheduledFuture<*>? = null
private val onAuthorizationWorker = ThreadLocal.withInitial { false }

private fun publishAuthorization(context: Context) {
    authorization = loadAuthorizationSnapshot(context) { isSameEnrollment(context, it) }
}

private class ObservationToken(
    val context: Context,
    val module: AndroidCollectionSource?,
    val ownerKey: String?,
    val generation: Long,
    val accepted: Boolean,
    val settingsVersion: Int?,
    private val captureQueue: UploadQueueTable? = module?.snapshotQueue,
) : CollectionPersistenceGuard {
    private val observedAt = SystemClock.elapsedRealtime()

    /**
     * A device-state snapshot or lifecycle broadcast is captured between its admission and its write: its queue and
     * that span on the server clock, when this boot was measured by admission. Read on the persistence worker, so a
     * measurement after admission cannot date a capture already in flight.
     */
    val snapshotCapture: Pair<UploadQueueTable, CaptureClockEvidence>?
        get() {
            val queue = captureQueue ?: return null
            val clock = ServerClock.of(context)
            val admitted = clock.captureTimeEvidenceAt(observedAt) ?: return null
            val written = clock.captureTimeEvidenceAt(SystemClock.elapsedRealtime())
                ?.takeIf { it.clockEpoch == admitted.clockEpoch } ?: return null
            return queue to CaptureClockEvidence(admitted.serverTimes.first..written.serverTimes.last, admitted.clockEpoch)
        }

    override fun capture(): CollectionPersistenceGuard = this
    override fun isCurrent(): Boolean {
        val current = authorization
        return accepted && (module == null || DistributionModulePolicy.supports(module)) &&
            ownerKey != null && current.ownerKey == ownerKey &&
            generation == (if (module == null) current.totalGeneration else current.generations[module])
    }
    override fun validate(): Boolean {
        if (!isCurrent()) return false
        val owner = ChronicleDb.getInstance(context).uploadServerDao().getConfiguredServer() ?: return false
        val fence = ResearchErasureFence(context)
        return ResearchErasureFence.enrollmentKey(owner) == ownerKey && isSameEnrollment(context, owner) &&
            generation == (if (module == null) AndroidCollectionSource.values().sumOf(fence::generation) else fence.generation(module))
    }
    override fun persist(persist: () -> Unit): Boolean = persistResult(persist) == CollectionPersistenceResult.PERSISTED
    override fun <T> outsideCaptureWindows(rows: List<T>, capturedAt: (T) -> Long?): List<T> =
        capturedOutsideWindows(context, rows, capturedAt)
    override fun persistResult(persist: () -> Unit): CollectionPersistenceResult = barrier.withReadLease {
        val previousObservation = capturedObservation.get()
        capturedObservation.set(this)
        try {
            if (!validate()) CollectionPersistenceResult.REFUSED
            else if (module == AndroidCollectionSource.USAGE_EVENTS) persistGuarded(context, module, persist)
            else {
                val previous = admittedOrigins.get()
                admittedOrigins.set(previous.orEmpty() + module?.let(::setOf).orEmpty())
                try { persistGuarded(context, null, persist) }
                finally { admittedOrigins.set(previous) }
            }
        } finally { capturedObservation.set(previousObservation) }
    }
}

/**
 * Under the stop: records what the poll published, drops every queued row captured inside a window, and returns to
 * their queues the clock holds no window overlaps any more.
 */
private fun applyPublishedWindows(context: Context, fence: ResearchErasureFence, windows: List<CaptureWindow>,
                                  hardStop: HardStop?, resumedOwner: UploadServerEntity?) {
    val db = ChronicleDb.getInstance(context)
    fence.recordCaptureWindows(windows, hardStop) { CollectionHardStop.clearQueues(db, fence, CollectionHardStop.UNTIMED_QUEUES) }
    val published = fence.queuedCaptureWindows()
    val boundary = hardStop?.takeIf { it.generation > 0 }?.at?.toInstant()
    val closed = windows.singleOrNull { it.start.toInstant() == boundary && it.end != null }
    fun prune(stop: ResumedStopCounts?) {
        dropQueuedCapturesInside(db, published, stop)
        eraseOverlappingUsageReceipts(context, db, fence, published)
    }
    if (resumedOwner != null && closed != null) {
        val interval = closed.start.toInstant().toEpochMilli() until checkNotNull(closed.end).toInstant().toEpochMilli()
        CollectionHardStop.countStopDeletions(db, resumedOwner) { counting ->
            val stop = if (counting) ResumedStopCounts(interval) else null
            // Resolve duplicates while the copies from an interrupted drain are still in Room.
            if (stop != null) CollectionHardStop.measure {
                stop.buffered(context, db, resumedOwner, published)
            }
            prune(stop)
            stop?.counts.orEmpty()
        }
    } else if (!published.empty) db.runInTransaction { prune(null) }
    releaseClockHolds(db, published)
}

private fun eraseOverlappingUsageReceipts(
    context: Context, db: ChronicleDb, fence: ResearchErasureFence, windows: QueueCaptureWindows,
) {
    val owner = db.uploadServerDao().getConfiguredServer() ?: return
    val generation = fence.generation(AndroidCollectionSource.USAGE_EVENTS)
    val frame = UsageClockFrameTracker.of(context).observe()
    val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    val clockKnown = ServerClock.of(context).serverUpperBoundNow() != null && boot >= 0
    UsageOccurrenceIdentity.forOwner(db.lifecycleStateDao(), owner, generation).eraseWindows { receipt ->
        val step = frame.shift - receipt.shift
        !clockKnown || receipt.epoch != frame.epoch || receipt.boot != boot ||
            windows.overlapsUsageWindow(receipt.start until receipt.end) ||
            windows.overlapsUsageWindow((receipt.start + step) until (receipt.end + step))
    }
}

private fun persistWithSettingsEvidence(context: Context, persist: () -> Unit,
    version: Int? = capturedObservation.get().let { if (it == null) authorization.settingsVersion else it.settingsVersion },
) {
    val db = ChronicleDb.getInstance(context)
    db.runInTransaction {
        val dao = db.lifecycleStateDao()
        val key = QUEUE_CAPTURE_VERSION_KEY
        val previous = dao.get(key)
        dao.upsert(LifecycleStateEntity(key,
            (version ?: CollectionUploadEvidence.UNKNOWN_SETTINGS_VERSION).toString(), 0))
        val evidence = db.uploadQueueEvidenceDao()
        val lastRow = evidence.lastRowNumber()
        try {
            persist()
            val queuedBy = ServerClock.of(context).serverUpperBoundNow()
            queuedBy?.let { evidence.markNewRowsQueuedBy(lastRow, it) }
            settleNewCaptures(db, ResearchErasureFence(context).queuedCaptureWindows(), lastRow, queuedBy != null,
                capturedObservation.get()?.snapshotCapture)
        }
        finally {
            if (previous == null) dao.delete(key)
            else dao.upsert(previous)
        }
    }
}

private enum class OwnerVerification { SNAPSHOT, CURRENT }
private enum class EnrollmentAdmissionRequest { ACTIVE, ANY_PARTICIPATION_STATUS, STORAGE_RECOVERY }

private fun ownerAdmission(context: Context, verification: OwnerVerification): OwnerAdmission {
    authorizationContext = context.applicationContext
    val snapshot = authorization
    if (snapshot.owner == null) return OwnerAdmission.Refused.NO_OWNER
    if (persistenceFailureClosed) return OwnerAdmission.Refused.PERSISTENCE_CLOSED
    if (verification == OwnerVerification.CURRENT && !ResearchPersistenceGate.isSameEnrolledOwner(context, snapshot.owner)) {
        return OwnerAdmission.Refused.ENROLLMENT_UNAVAILABLE
    }
    return snapshot.admission
}

private fun isSameEnrollment(context: Context, expected: UploadServerEntity): Boolean {
    val settings = EnrollmentSettings(context)
    if (settings.getStudyId().toString() != expected.studyId ||
        settings.getParticipantId() != expected.participantId) return false
    val current = ChronicleDb.getInstance(context).uploadServerDao().getConfiguredServer()
        ?: return false
    return current.id == expected.id && current.createdAt == expected.createdAt &&
        current.enrollmentIssuedAtEpochMillis == expected.enrollmentIssuedAtEpochMillis &&
        current.enrollmentIdentity() == expected.enrollmentIdentity()
}

private fun isSameActiveOwner(context: Context, expected: UploadServerEntity): Boolean {
    return isActiveEnrollmentOrThrow(context) && isSameEnrollment(context, expected)
}

private fun <T : Any> runOperation(context: Context, allowed: (Context) -> Boolean, operation: () -> T): T? {
    val appContext = context.applicationContext
    if (ResearchErasureFence(appContext).hasPendingErasures()) ResearchPersistenceGate.enqueueErasureReplay(appContext)
    return ResearchPersistenceGate.withReadLease {
        if (!allowed(appContext)) null else operation()
    }
}

private fun persistGuarded(
    context: Context,
    moduleId: AndroidCollectionSource?,
    persist: () -> Unit,
): CollectionPersistenceResult = barrier.withReadLease {
    val appContext = context.applicationContext
    val moduleAdmitted = moduleId == null || moduleId in admittedOrigins.get().orEmpty() ||
        CollectionLoopStore.of(appContext).collects(moduleId)
    if (!isActiveEnrollmentOrThrow(appContext, request = EnrollmentAdmissionRequest.STORAGE_RECOVERY) || !moduleAdmitted) {
        CollectionPersistenceResult.REFUSED
    } else if (persistenceFailureClosed || !StorageAdmission.allowed(appContext)) {
        CollectionPersistenceResult.STORAGE_UNAVAILABLE
    } else {
        persistWithSettingsEvidence(appContext, persist)
        CollectionPersistenceResult.PERSISTED
    }
}

private fun isActiveEnrollmentOrThrow(
    context: Context,
    request: EnrollmentAdmissionRequest = EnrollmentAdmissionRequest.ACTIVE,
): Boolean {
    if (ResearchErasureFence(context).hasPendingErasures()) return false
    if ((request != EnrollmentAdmissionRequest.STORAGE_RECOVERY && persistenceFailureClosed) || !collectionOwnerIsCurrent(context)) return false
    val settings = EnrollmentSettings(context)
    val participationAllowed = request == EnrollmentAdmissionRequest.ANY_PARTICIPATION_STATUS ||
        settings.getParticipationStatus() == ParticipationStatus.ENROLLED
    return participationAllowed &&
        settings.isEnrolledOrThrow() &&
        WithdrawalStateStore(context).stateOrThrow() == WithdrawalState.NONE
}

private fun canDrainEnrolledQueues(context: Context): Boolean =
    isActiveEnrollmentOrThrow(context, request = EnrollmentAdmissionRequest.ANY_PARTICIPATION_STATUS) &&
        EnrollmentSettings(context).getParticipationStatus() in setOf(ParticipationStatus.ENROLLED,
            ParticipationStatus.PAUSED, ParticipationStatus.COLLECTION_COMPLETED) &&
        !CollectionHardStop.applies(context)

private data class AuthorizationSnapshot(
    val owner: UploadServerEntity? = null,
    val ownerKey: String? = null,
    val generations: Map<AndroidCollectionSource, Long> = emptyMap(),
    val accepted: Set<AndroidCollectionSource> = emptySet(),
    val admission: OwnerAdmission = OwnerAdmission.Refused.NO_OWNER,
    val totalGeneration: Long = 0,
    val enrolled: Boolean = false,
    val settingsVersion: Int? = null,
) {
    val active: Boolean get() = admission is OwnerAdmission.Admitted
}

/** The modules whose capture the fence counts as running; the settings apply records the same set. */
internal fun collectingModules(states: Collection<CollectionModuleState>): Set<AndroidCollectionSource> =
    states.filter { it.collectsWhenEnrolled && DistributionModulePolicy.supports(it.moduleId) }.mapTo(linkedSetOf()) { it.moduleId }

private fun loadAuthorizationSnapshot(context: Context, matchesEnrollment: (UploadServerEntity) -> Boolean): AuthorizationSnapshot {
    val fence = ResearchErasureFence(context)
    val owner = ChronicleDb.getInstance(context).uploadServerDao().getConfiguredServer()
    val enrolled = owner != null && matchesEnrollment(owner) && EnrollmentSettings(context).isEnrolledOrThrow()
    val admission = decideOwnerAdmission(owner, EnrollmentSettings(context).getParticipationStatus(),
        enrolled && WithdrawalStateStore(context).stateOrThrow() == WithdrawalState.NONE && !fence.hasPendingErasures())
    val active = when (admission) {
        is OwnerAdmission.Admitted -> {
            true
        }
        else -> false
    }
    val states = CollectionLoopStore.of(context).loadAll()
    val halted = CollectionLoopStore.of(context).haltedByDeclinedRequired()
    val accepted = collectingModules(states.values)
    fence.reconcileHaltSuspension(halted)
    fence.reconcileModuleCollection(accepted)
    val generations = AndroidCollectionSource.values().associateWith(fence::generation)
    return AuthorizationSnapshot(
        owner = owner,
        ownerKey = owner?.let(ResearchErasureFence::enrollmentKey),
        generations = generations,
        accepted = if (active && !halted) accepted else emptySet(),
        admission = admission,
        totalGeneration = generations.values.sum(),
        enrolled = enrolled,
        settingsVersion = states.values.maxOfOrNull { it.appliedVersion }?.takeIf { it > 0 },
    )
}

/**
 * A pause keeps the foreground services (sensors, device monitoring) running for a background resume,
 * which Android 12+ could not start again
 * (https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start);
 * only a terminal status releases them.
 */
internal fun participationRetainsServices(status: ParticipationStatus?): Boolean =
    status == ParticipationStatus.ENROLLED || status == ParticipationStatus.PAUSED

private fun decideOwnerAdmission(owner: UploadServerEntity?, status: ParticipationStatus, available: Boolean): OwnerAdmission =
    when {
        owner == null -> OwnerAdmission.Refused.NO_OWNER
        !available -> OwnerAdmission.Refused.ENROLLMENT_UNAVAILABLE
        status == ParticipationStatus.ENROLLED -> OwnerAdmission.Admitted(owner)
        status == ParticipationStatus.PAUSED || status == ParticipationStatus.COLLECTION_COMPLETED -> OwnerAdmission.Stopped(owner, status)
        else -> OwnerAdmission.Refused.ENROLLMENT_UNAVAILABLE
    }
