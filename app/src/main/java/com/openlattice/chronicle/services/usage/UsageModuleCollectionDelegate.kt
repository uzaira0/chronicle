package com.openlattice.chronicle.services.usage

import com.openlattice.chronicle.services.upload.recordUsageLogRead
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.google.common.base.Stopwatch
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.CollectionUploadEvidence
import com.openlattice.chronicle.collection.core.CollectionWindow
import com.openlattice.chronicle.collection.core.ObservationScope
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.state.CollectionGate
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.StudyPhoneSettings
import com.openlattice.chronicle.collection.state.routeUsageRows
import com.openlattice.chronicle.collection.state.usageLogReaders
import com.openlattice.chronicle.collection.state.writeRoutedUsageRows
import com.openlattice.chronicle.collection.sink.UsageEventSink
import com.openlattice.chronicle.collection.usage.DaoUsagePollCheckpointStore
import com.openlattice.chronicle.collection.usage.SystemUsageEventPoller
import com.openlattice.chronicle.collection.usage.UsageClockFrame
import com.openlattice.chronicle.collection.usage.UsageCursorMovedException
import com.openlattice.chronicle.collection.usage.UsageEventsCollectionModule
import com.openlattice.chronicle.collection.usage.UsageModulePersistence
import com.openlattice.chronicle.collection.usage.UsagePollOutcome
import com.openlattice.chronicle.constants.TelemetryEvents
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.sensors.UsageEventsChronicleSensor
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.DECISION_SEQ_KEY
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.nextQueueWriteTimestamp
import com.openlattice.chronicle.telemetry.LocalTelemetry
import com.openlattice.chronicle.time.ServerClock
import com.openlattice.chronicle.time.UsageClockFrameTracker
import com.openlattice.chronicle.storage.labelTimeline
import java.util.TreeMap
import java.util.concurrent.TimeUnit

/** Polls and persists usage through the consent-gated collection module. */
class UsageModuleCollectionDelegate(context: Context) : UsageCollectionDelegateBase(context) {
    private lateinit var usageModule: UsageEventsCollectionModule
    private lateinit var usageEventSink: UsageEventSink
    private lateinit var checkpoints: DaoUsagePollCheckpointStore

    override fun monitorUsage(): Boolean {
        while (true) {
            try { return pollUsage() }
            catch (_: UsageCursorMovedException) {
                Log.i(TAG, "Usage cursor changed; reading the remaining window")
            }
        }
    }

    private fun pollUsage(): Boolean {
        Log.i(TAG, "usage monitoring worker initialized")
        LocalTelemetry.logEvent(TelemetryEvents.USAGE_START, null)

        // only stop monitoring if data collection has been explicitly turned off
        val participationStatus = settings.getParticipationStatus()
        if (participationStatus != ParticipationStatus.ENROLLED) {
            Log.i(TAG, "Participant is not enrolled in active data collection (status = $participationStatus)")
            return true
        }

        // Collection loop closure gate: the usage log is read while any type it feeds (App Usage, System Events,
        // In-App Sections, Notifications, Settings History) is server-enabled AND acknowledged on-device.
        if (usageLogReaders.none { CollectionGate.collects(context, it) }) {
            Log.i(TAG, "No usage-log data type is server-enabled/acknowledged; skipping collection")
            return true
        }

        Log.d(
            javaClass.name,
            "Collecting Usage Information. Service $serviceId has been running for ${
                sw.elapsed(TimeUnit.SECONDS)
            } seconds."
        )
        return collectWindow()
    }

    /** Opens the usage module inside admission's read lease; returns the authorized capture scope. */
    private fun openUsageModule(
        elapsedAtPoll: Long,
        frameAtPoll: UsageClockFrame,
        clockFrame: UsageClockFrameTracker,
        boot: Int,
    ): ObservationScope? = ResearchPersistenceGate.withReadLease {
        val scope = ResearchPersistenceGate.usageReaderScope(context) ?: return@withReadLease null
        usageEventSink = revisionedUsageSink()
        checkpoints = DaoUsagePollCheckpointStore(chronicleDb.usagePollCheckpointDao(), scope.key, scope.floorMillis,
            elapsedAtPoll, boot,
            ServerClock.of(context).serverTimeBoundsAt(elapsedAtPoll), frameAtPoll, clockFrame::observe)
        val initialStart = checkpoints.readOrRememberStart {
            maxOf(scope.floorMillis, UsageEventsChronicleSensor(context).previousPollTimestamp())
        }
        usageModule = UsageEventsCollectionModule(
            poller = SystemUsageEventPoller(context),
            checkpointStore = checkpoints,
            previousPollTimestampFallback = { initialStart },
        )
        scope
    }

    private fun collectWindow(): Boolean {
        val w = Stopwatch.createStarted()
        // Read UsageStats' frame before the poll's clocks: a step after this is caught at commit and read again.
        val clockFrame = UsageClockFrameTracker.of(context)
        val frameAtPoll = clockFrame.observe()
        val elapsedAtPoll = SystemClock.elapsedRealtime()
        val currentPollTimestamp = System.currentTimeMillis()
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        val scope = openUsageModule(elapsedAtPoll, frameAtPoll, clockFrame, boot)
            ?.takeIf { currentPollTimestamp > it.floorMillis } ?: return true
        // Participant labels are an optional field authorized by USER_IDENTIFICATION, not an
        // implicit part of android_usage_events: the sink keeps a label only on events captured while that
        // module collected. The participant's local switch still withholds every label.
        val users = if (settings.isUserIdentificationSwitchOn()) userStorageQueue.labelTimeline() else TreeMap()

        // Usage poll runs through the collection module over the UsageEventPoller seam.
        // The module resolves the previous poll timestamp from the checkpoint cursor.
        val outcome = usageModule.pollWindow(
            users,
            CollectionWindow(startEpochMs = scope.floorMillis, endEpochMs = currentPollTimestamp),
        ) ?: return true
        // The sink projects the optional fields by the decision that held at each event's capture
        // time. Keep the upstream combined UsageStats event sequence intact. Supplemental device-state
        // broadcasts have their own persistence path and are not synthesized into each poll.
        val events = outcome.events
        // Chronicle Diagnostics keeps each read: the window asked for and how many rows came back.
        recordUsageLogRead(context, outcome.queriedFrom, outcome.currentPollTimestamp, events.size)
        if (events.isEmpty()) Log.i(TAG, "No sensors reported any data since last poll.")
        if (!persistUsageQueueAndCheckpoint(scope.key, outcome, frameAtPoll, boot) || events.isEmpty()) return true

        return finishUsageCollection(events, w, users, currentPollTimestamp, usageEventSink)
    }

    /**
     * Writes the queue entries through [UsageEventSink] and commits the usage-events
     * checkpoint inside one Room transaction, from the cursor this poll read. The transactional
     * write+checkpoint logic is extracted into [UsageModulePersistence] so it is JVM-unit
     * testable; here it is wired to the real `ChronicleDb` transaction runner.
     */
    private fun persistUsageQueueAndCheckpoint(
        scopeKey: String,
        outcome: UsagePollOutcome,
        frame: UsageClockFrame,
        boot: Int,
    ): Boolean {
        val dao = chronicleDb.lifecycleStateDao()
        val identity = UsageOccurrenceIdentity(dao, scopeKey)
        val retry = UsageWriteRetry(chronicleDb, scopeKey, frame)
        // Access or consent can change between the event and bucket reads. Retry the whole
        // window rather than advancing its cursor on a refused second read.
        val coverage = ResearchPersistenceGate.withReadLease {
            val scope = ResearchPersistenceGate.usageReaderScope(context)
            if (scope?.key == scopeKey) outcome.usageCoverage(context) else null
        } ?: return false
        val events = reserveEvents(scopeKey, outcome, retry) ?: return false
        lateinit var poll: UsageIdentityPoll
        val persisted = UsageModulePersistence.persist(
            prepareEntries = {
                val scope = ResearchPersistenceGate.usageReaderScopeForWrite(context)
                check(scope.key == scopeKey)
                poll = UsageIdentityPoll(identity.read(), frame, boot, outcome,
                    checkpoints.corroboratesCursor(outcome.previousPollTimestamp, outcome.currentPollTimestamp))
                val activityScope = ResearchPersistenceGate.observationScope(context, AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS)
                if (events.any { it is ExtractedUsageEvent && scope.suspends(it.timestamp.toInstant().toEpochMilli()) }) {
                    throw UsageCursorMovedException("capture windows changed during usage persistence")
                }
                val identified = poll.assign(retry.unsaved(events), activityScope)
                if (identified.isEmpty()) emptyList()
                else buildUsageQueueEntries(identified, chronicleDb.nextQueueWriteTimestamp()) { rand.nextLong() }
            },
            currentPollTimestamp = outcome.currentPollTimestamp,
            sink = usageEventSink,
            commitCheckpoint = {
                if (retry.recovered(events)) {
                    usageModule.commitCheckpoint(outcome)
                    // An unsettled clock may intentionally leave the checkpoint behind for a reread.
                    if (checkpoints.readPreviousPollTimestamp() == outcome.currentPollTimestamp) {
                        val scope = ResearchPersistenceGate.usageReaderScopeForWrite(context)
                        check(scope.key == scopeKey)
                        chronicleDb.recordUsageCoverage(scope, outcome, coverage)
                    }
                } else if (checkpoints.readPreviousPollTimestamp() != outcome.previousPollTimestamp ||
                    checkpoints.clockSteppedDuringPoll()) throw UsageCursorMovedException()
                poll.updatedState()?.let(identity::write)
            },
            transaction = { body -> chronicleDb.runInTransaction(body) },
        )
        if (!persisted) return false
        if (poll.uncertainCount != 0) {
            Log.i(TAG, "Usage identity recovery: uncertain_reread=${poll.uncertainCount}")
        }
        return true
    }

    private fun reserveEvents(scopeKey: String, outcome: UsagePollOutcome, retry: UsageWriteRetry) =
        ResearchPersistenceGate.withReadLease {
            val scope = ResearchPersistenceGate.usageReaderScope(context)
            if (scope?.key != scopeKey) return@withReadLease null
            val admitted = outcome.events.filterNot { it is ExtractedUsageEvent &&
                scope.suspends(it.timestamp.toInstant().toEpochMilli()) }
            chronicleDb.runInTransaction {
                if (checkpoints.readPreviousPollTimestamp() != outcome.previousPollTimestamp ||
                    checkpoints.clockSteppedDuringPoll()) throw UsageCursorMovedException()
                retry.reserve(admitted, outcome.queriedFrom)
            }
            admitted
        }

    /** Split inside admission's lease: a settings apply may have finished while the provider was reading. */
    private fun revisionedUsageSink(): UsageEventSink {
        val sink = ResearchPersistenceGate.usageSink(context)
        // The poll persists while the enrollment is active and no data type was erased since admission (the total
        // generation); each row's own type then decides it, and App Usage rows go through [sink]'s scope.
        return UsageEventSink(storageQueue, persistenceGuard = ResearchPersistenceGate.captureObservation(context, null),
            writeEntries = { entries ->
            val revisions = revisionTimeline(chronicleDb, checkNotNull(ResearchPersistenceGate.currentOwnerKey()))
            val latest = revisions.lastEntry()?.key
            val decisionSeq = currentDecisionSeq(chronicleDb)
            val ownerScopes = ResearchPersistenceGate.usageOwnerScopes(context)
            val originalChronicle = StudyPhoneSettings.originalChronicle(context)
            entries.forEach { entry ->
                val groups = JsonSerializer.deserializeQueueEntry(entry.data).groupBy { sample ->
                    val capturedAt = (sample as ExtractedUsageEvent).timestamp.toInstant().toEpochMilli()
                    val revision = revisions.floorEntry(capturedAt)
                    if (revision == null) Revision(ResearchPersistenceGate.currentSettingsVersion(), decisionSeq)
                    else if (revision.key == latest) revision.value.copy(decisionSeq = decisionSeq)
                    else revision.value
                }
                groups.forEach { (capture, samples) ->
                    // Rows of System Events, Settings History, Notifications and In-App Sections go to their own
                    // queues in this transaction, under the same capture revision; dataQueue keeps App Usage only.
                    val routed = routeUsageRows(samples.filterIsInstance<ExtractedUsageEvent>(), originalChronicle) { owner, at ->
                        ownerScopes[owner]?.admits(at) == true
                    }
                    writeRoutedUsageRows(chronicleDb, routed, capture.settingsVersion, capture.decisionSeq)
                    if (routed.appUsage.isEmpty()) return@forEach
                    // Allocated above every queued row, after the preceding group: each row at or past it is this group's,
                    // including rows a bounded insert splits off an oversized payload.
                    val from = chronicleDb.nextQueueWriteTimestamp(entry.writeTimestamp)
                    val result = sink.writeAdmitted(buildUsageQueueEntries(routed.appUsage, from) { rand.nextLong() })
                    if (result is ModuleResult.Failed) throw result.error
                    check(result.isSuccess) { "usage revision write did not persist" }
                    // The sink may have removed every sample in a suspended window. Stamp only inserted rows,
                    // in the same transaction as their payload and checkpoint; the admission and field gates stay shared.
                    val evidence = chronicleDb.uploadQueueEvidenceDao()
                    evidence.put(evidence.get(UploadQueueTable.USAGE.name, storageQueue.keysFrom(from)).map {
                        it.copy(settingsVersion = capture.settingsVersion, decisionSeq = capture.decisionSeq)
                    })
                }
            }
        })
    }

    private data class Revision(val settingsVersion: Int?, val decisionSeq: Long?)

    companion object {
        private const val REVISION_VERSION = "settingsVersion"
        private const val REVISION_DECISION = "decisionSeq"
        private fun revisionKey(ownerKey: String) = "usage_revisions:$ownerKey"

        private fun revisionTimeline(db: ChronicleDb, ownerKey: String): TreeMap<Long, Revision> =
            TreeMap<Long, Revision>().apply {
                // Persist native maps, so release shrinking cannot rename a reflected model's fields.
                JsonSerializer.fromJson<Map<Long, Map<String, Long?>>>(
                    db.lifecycleStateDao().get(revisionKey(ownerKey))?.value ?: "{}"
                ).orEmpty().forEach { (at, capture) ->
                    put(at, Revision(capture[REVISION_VERSION]?.let(Math::toIntExact), capture[REVISION_DECISION]))
                }
            }

        private fun currentDecisionSeq(db: ChronicleDb): Long? =
            db.lifecycleStateDao().get(DECISION_SEQ_KEY)?.value?.toLong()
                ?.takeIf { it != CollectionUploadEvidence.UNKNOWN_DECISION_SEQ }

        /** Caller holds the settings stop and commits this timeline with the reconciled module states. */
        internal fun recordSettingsRevision(context: Context, ownerKey: String, previousVersion: Int?,
                                            version: Int, at: Long) {
            val db = ChronicleDb.getInstance(context)
            val revisions = revisionTimeline(db, ownerKey)
            val appliedVersion = version.takeIf { it != CollectionUploadEvidence.UNKNOWN_SETTINGS_VERSION }
            if (revisions.isEmpty()) revisions[Long.MIN_VALUE] = Revision(previousVersion ?: appliedVersion, null)
            if (revisions.lastEntry()?.value?.settingsVersion == appliedVersion) return
            // Freeze the closing revision's decisions before a later re-consent can replace its acceptance.
            val previous = checkNotNull(revisions.lastEntry())
            revisions[previous.key] = previous.value.copy(decisionSeq = currentDecisionSeq(db))
            // As with labelTimeline, a later revision in an earlier clock frame supersedes that frame's future.
            revisions.tailMap(at, true).clear()
            revisions[at] = Revision(appliedVersion, null)
            db.lifecycleStateDao().upsert(LifecycleStateEntity(revisionKey(ownerKey),
                JsonSerializer.toJson(revisions.mapValues { (_, capture) -> mapOf(
                    REVISION_VERSION to capture.settingsVersion?.toLong(), REVISION_DECISION to capture.decisionSeq)
                }), at))
        }
    }
}
