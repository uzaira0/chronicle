package com.openlattice.chronicle.services.upload

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.collection.AndroidCaptureHoldReason
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.serializeMalformedRow
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.SharedDevicePromptOutcome
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.core.PullAccounting
import com.openlattice.chronicle.collection.state.CollectionHardStop
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.preferences.EncryptedPrefsHelper
import com.openlattice.chronicle.preferences.PARTICIPANT_ID
import com.openlattice.chronicle.preferences.STUDY_ID
import com.openlattice.chronicle.serialization.ChronicleCallException
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LocalDataQuarantineEntity
import com.openlattice.chronicle.storage.QuarantinedQueueRow
import com.openlattice.chronicle.storage.DiagnosticDeliveryState
import com.openlattice.chronicle.storage.DiagnosticDetail
import com.openlattice.chronicle.storage.UploadDiagnosticEntity
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.UploadSizeRejection
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import javax.net.ssl.SSLException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import retrofit2.HttpException

private const val DIAGNOSTICS_TAG = "LocalUploadDiagnostics"
enum class LocalUploadModuleFamily {
    USAGE_LIFECYCLE, BATTERY, DEVICE_TELEMETRY, SENSOR, APP_RUNTIME,
    INTERACTION, AUDIO_ACTIVITY, AUDIO_CONTENT, NOTIFICATION, SLEEP,
    ACTIVITY_RECOGNITION, HEALTH, CONNECTIVITY, APP_NETWORK, DEVICE_SETTINGS, LOCAL_STORE, SHARED_DEVICE_USE;

    val uploadLabel: String
        get() = UploadQueueTable.entries.singleOrNull { it.uploaded && uploadFamily(it) == this }?.name ?: name
}

enum class UploadFailureIssue(val errorType: String) {
    HTTP_SERVER_ERROR("http_server_error"),
    HTTP_CLIENT_ERROR("http_client_error"),
    TIMEOUT("timeout"),
    DNS_FAILURE("dns_failure"),
    TLS_FAILURE("tls_failure"),
    CONNECTION_FAILURE("connection_failure"),
    UPLOAD_FAILURE("upload_failure"),
}

enum class LocalOperationalIssue {
    APP_CRASH, APP_CRASH_NATIVE, APP_ANR,
    SAMPLE_QUARANTINED, LOCAL_BUFFER_OVERFLOW, LOCAL_REQUEUE_OVERFLOW,
    LOCAL_WRITE_FAILED, LOCAL_SHUTDOWN_DROPPED, COLLECTION_GATE_DROPPED,
    MODULE_POLICY_ERASED,
    DIRECT_BOOT_CAPACITY_DROPPED, DIRECT_BOOT_CORRUPT_RECORD,
    COLLECTION_PAUSED_STORAGE, COLLECTION_ACCESS_MISSING, USAGE_HISTORY_EXPIRED,
    // Chronicle Diagnostics occurrences (19 Dec); each carries its fields in DiagnosticDetail.
    /** A process exit for any reason other than the three above; DiagnosticDetail.exitReason names it. */
    PROCESS_EXIT,
    /** Chronicle was updated since the last check; DiagnosticDetail names the versions before and after. */
    CHRONICLE_UPDATED,
    /** One read of the usage log: its window and how many rows Android returned. */
    USAGE_LOG_READ,
    /** Android moved Chronicle itself to another standby bucket. */
    CHRONICLE_STANDBY_BUCKET,
    /** The participant turned Chronicle's background restriction on or off. */
    CHRONICLE_BACKGROUND_RESTRICTION,
    /** A Shared Device Use prompt was shown, answered, dismissed or replaced unanswered. */
    SHARED_DEVICE_PROMPT,
}

/**
 * Occurrences that describe what happened rather than a loss or a failure. They upload as Chronicle Diagnostics but stay
 * out of the participant's daily problem summary, where a usage-log read every poll would bury the problems. Kept
 * outside the enum body so the contract drift check reads only the enum's entries.
 */
val RECORD_ONLY_ISSUES: Set<String> = setOf(LocalOperationalIssue.PROCESS_EXIT, LocalOperationalIssue.CHRONICLE_UPDATED,
    LocalOperationalIssue.USAGE_LOG_READ, LocalOperationalIssue.CHRONICLE_STANDBY_BUCKET,
    LocalOperationalIssue.CHRONICLE_BACKGROUND_RESTRICTION, LocalOperationalIssue.SHARED_DEVICE_PROMPT)
    .mapTo(mutableSetOf()) { it.name }

/** Count non-replayable sink refusals and failed writes. */
fun countAbandonedGateBatch(result: ModuleResult, records: Int,
                            record: (Int) -> Unit) {
    if (!result.isSuccess && records > 0) record(records)
}

fun recordForExpectedOwner(context: Context, expectedOwner: UploadServerEntity?,
                           family: LocalUploadModuleFamily, issue: LocalOperationalIssue, records: Int,
                           sensor: AndroidCollectionSource? = null, onRecorded: (() -> Unit)? = null) {
    if (records <= 0 || expectedOwner == null) return
    runCatching {
        ResearchPersistenceGate.runIfExpectedOwner(
            context, expectedOwner,
        ) {
            LocalUploadDiagnosticsStore.of(context).recordOperational(family, issue, records, sensor = sensor)
            onRecorded?.invoke()
            true
        }
    }.onFailure { Log.e(DIAGNOSTICS_TAG, "Unable to record enrollment-bound collection loss", it) }
}

fun recordAbandonedGateBatch(context: Context, expectedOwner: UploadServerEntity?, family: LocalUploadModuleFamily,
                             result: ModuleResult, records: Int) {
    countAbandonedGateBatch(result, records) { count ->
        val issue = if (result is ModuleResult.Failed)
            LocalOperationalIssue.LOCAL_WRITE_FAILED else LocalOperationalIssue.COLLECTION_GATE_DROPPED
        recordForExpectedOwner(context, expectedOwner, family, issue, count)
    }
}

/** Pull accounting that charges a dropped or failed write to the enrollment captured before the read. */
fun gateBatchAccounting(context: Context, family: LocalUploadModuleFamily): PullAccounting = PullAccounting(
    ownerForSample = { ResearchPersistenceGate.captureOwner(context) },
    accountWriteResult = { owner, result, count -> recordAbandonedGateBatch(context, owner, family, result, count) },
)

/**
 * One immutable occurrence or one uncovered usage interval. Occurrences are never merged, because a pause
 * the phone has not seen may separate them; the server filters each one by the participation window.
 */
data class LocalUploadIssueBucket(
    val day: String,
    val moduleFamily: String,
    val issue: String,
    val count: Int,
    val id: String = UUID.randomUUID().toString(),
    val firstOccurredAt: String = OffsetDateTime.now(ZoneOffset.UTC).toString(),
    val lastOccurredAt: String = firstOccurredAt,
    val httpStatus: Int? = null,
    val errorType: String? = null,
    val deliveryState: DiagnosticDeliveryState = DiagnosticDeliveryState.PENDING,
    val detail: DiagnosticDetail? = null,
) {
    fun settled(outcome: DiagnosticDeliveryState) = copy(deliveryState = outcome.asOutcome())
}

interface LocalUploadDiagnosticsPersistence {
    fun load(): List<LocalUploadIssueBucket>
    fun save(buckets: List<LocalUploadIssueBucket>)
    fun clear() = save(emptyList())
}

class LocalUploadDiagnosticsStore(private val persistence: LocalUploadDiagnosticsPersistence) {
    fun record(moduleFamily: LocalUploadModuleFamily, issue: UploadDestinationIssue, day: LocalDate = LocalDate.now()) =
        recordRedacted(LocalUploadIssueBucket(day.toString(), moduleFamily.name, issue.name, 1))

    fun recordFailure(
        moduleFamily: LocalUploadModuleFamily,
        error: Exception,
        day: LocalDate = LocalDate.now(),
        occurredAt: OffsetDateTime = OffsetDateTime.now(ZoneOffset.UTC),
    ) {
        val status = uploadHttpStatus(error)
        val issue = classifyUploadFailure(error, status)
        recordRedacted(LocalUploadIssueBucket(day.toString(), moduleFamily.name, issue.name, 1,
            firstOccurredAt = occurredAt.toString(), lastOccurredAt = occurredAt.toString(),
            httpStatus = status, errorType = issue.errorType))
    }

    fun recordOperational(
        moduleFamily: LocalUploadModuleFamily,
        issue: LocalOperationalIssue,
        count: Int = 1,
        occurredAt: OffsetDateTime = OffsetDateTime.now(ZoneOffset.UTC),
        day: LocalDate = occurredAt.atZoneSameInstant(ZoneId.systemDefault()).toLocalDate(),
        sensor: AndroidCollectionSource? = null,
    ) {
        // Failed writes and missing access alone do not prove the sample was abandoned.
        val dropped = when (issue) {
            LocalOperationalIssue.LOCAL_BUFFER_OVERFLOW, LocalOperationalIssue.LOCAL_REQUEUE_OVERFLOW,
            LocalOperationalIssue.LOCAL_SHUTDOWN_DROPPED, LocalOperationalIssue.COLLECTION_GATE_DROPPED -> when (moduleFamily) {
                LocalUploadModuleFamily.SENSOR -> sensor
                LocalUploadModuleFamily.INTERACTION -> AndroidCollectionSource.ACCESSIBILITY_INTERACTION
                LocalUploadModuleFamily.NOTIFICATION -> AndroidCollectionSource.NOTIFICATION_ACTIVITY
                LocalUploadModuleFamily.BATTERY -> AndroidCollectionSource.BATTERY
                LocalUploadModuleFamily.CONNECTIVITY -> AndroidCollectionSource.CONNECTIVITY
                LocalUploadModuleFamily.DEVICE_SETTINGS -> AndroidCollectionSource.DEVICE_SETTINGS
                LocalUploadModuleFamily.SLEEP -> AndroidCollectionSource.SLEEP_SEGMENTS
                LocalUploadModuleFamily.ACTIVITY_RECOGNITION -> AndroidCollectionSource.ACTIVITY_RECOGNITION
                LocalUploadModuleFamily.USAGE_LIFECYCLE -> AndroidCollectionSource.DEVICE_LIFECYCLE
                else -> null
            }
            else -> null
        }
        if (count > 0) recordRedacted(LocalUploadIssueBucket(day.toString(), moduleFamily.name, issue.name, count,
            firstOccurredAt = occurredAt.toString(), lastOccurredAt = occurredAt.toString()), dropped)
    }

    /**
     * Stable event IDs make a retry after a process death safe before its watermark commits.
     * [ownerScope] (`studyId:participantId`) is the enrollment that observed the event; when this
     * store now belongs to a different enrollment the event is dropped, never re-attributed.
     */
    fun recordOperationalOnce(
        id: String,
        moduleFamily: LocalUploadModuleFamily,
        issue: LocalOperationalIssue,
        occurredAt: OffsetDateTime,
        ownerScope: String? = null,
        detail: DiagnosticDetail? = null,
    ) = withMutationLease {
        val day = occurredAt.atZoneSameInstant(ZoneId.systemDefault()).toLocalDate().toString()
        val bucket = LocalUploadIssueBucket(day, moduleFamily.name, issue.name, 1, id = id,
            firstOccurredAt = occurredAt.toString(), lastOccurredAt = occurredAt.toString(), detail = detail)
        if (persistence is RoomUploadDiagnosticsPersistence) {
            persistence.recordOnce(bucket, ownerScope)
        } else {
            val old = persistence.load()
            if (old.none { it.id == id }) persistence.save(old + bucket)
        }
    }

    private fun recordRedacted(occurrence: LocalUploadIssueBucket, dropped: AndroidCollectionSource? = null) = withMutationLease {
        if (persistence is RoomUploadDiagnosticsPersistence) persistence.record(occurrence, dropped)
        else persistence.save(persistence.load() + occurrence)
    }

    /**
     * The participant's own daily summary, never uploaded: one line per day and failure, whose [LocalUploadIssueBucket.count]
     * is the day's total, whose [LocalUploadIssueBucket.lastOccurredAt] is its latest occurrence's, and whose other fields
     * are its first occurrence's.
     */
    fun recent(days: Long = 7, today: LocalDate = LocalDate.now()): List<LocalUploadIssueBucket> {
        require(days > 0)
        val cutoff = today.minusDays(days - 1).toString()
        val occurrences = if (persistence is RoomUploadDiagnosticsPersistence) {
            persistence.recent(cutoff, today.toString())
        } else {
            persistence.load().filter { it.day >= cutoff && it.day <= today.toString() }
                .sortedWith(compareByDescending<LocalUploadIssueBucket> { it.day }.thenBy { it.moduleFamily }.thenBy { it.issue }
                    .thenBy { it.firstOccurredAt })
        }
        return occurrences.filter { it.issue !in RECORD_ONLY_ISSUES }
            .groupBy { listOf(it.day, it.moduleFamily, it.issue, it.httpStatus, it.errorType) }.values
            .map { day ->
                day.first().copy(count = day.sumOf { it.count }, lastOccurredAt = day.maxBy(::occurrenceInstant).lastOccurredAt)
            }
    }

    // ISO strings of differing precision do not sort as text; an unreadable time sorts first.
    private fun occurrenceInstant(bucket: LocalUploadIssueBucket): Instant =
        runCatching { OffsetDateTime.parse(bucket.lastOccurredAt).toInstant() }.getOrDefault(Instant.MIN)

    fun clear() = synchronized(mutationLock) { persistence.clear() }

    /** The oldest unsettled occurrences; rows are immutable, so a failed upload resends exactly these. */
    fun pending(): List<LocalUploadIssueBucket> = withMutationLease {
        if (persistence is RoomUploadDiagnosticsPersistence) {
            persistence.unreportedOversizedRows().forEach { row ->
                val table = UploadQueueTable.entries.singleOrNull { it.tableName == row.sourceTable }
                val family = table?.takeIf { it.uploaded }?.let(::uploadFamily) ?: LocalUploadModuleFamily.LOCAL_STORE
                recordOperationalOnce(row.id, family, LocalOperationalIssue.SAMPLE_QUARANTINED, OffsetDateTime.parse(row.createdAt))
            }
            return@withMutationLease persistence.pending()
        }
        persistence.load().filter { it.deliveryState == DiagnosticDeliveryState.PENDING }
            .sortedWith(compareBy<LocalUploadIssueBucket> { it.firstOccurredAt }.thenBy { it.id })
            .take(MAX_UPLOAD_BATCH)
    }

    /** Settles each occurrence as the server's receipt names it: stored rows DELIVERED, refused rows DISCARDED. */
    fun settle(receipt: UploadReceipt) = settle(receipt, null)

    internal fun settle(receipt: UploadReceipt, backup: BackupResponse?) = synchronized(mutationLock) {
        val outcomes = receipt.acceptedIds.associate { it.toString() to DiagnosticDeliveryState.DELIVERED } +
            receipt.discardedIds.associate { it.toString() to DiagnosticDeliveryState.DISCARDED }
        if (outcomes.isEmpty()) return@synchronized
        if (persistence is RoomUploadDiagnosticsPersistence) {
            persistence.settle(outcomes, backup)
            return@synchronized
        }
        persistence.save(persistence.load().map { bucket ->
            outcomes[bucket.id]?.takeIf { bucket.deliveryState == DiagnosticDeliveryState.PENDING }?.let(bucket::settled) ?: bucket
        })
    }

    fun quarantineMalformed(ids: Set<String>, reason: UploadSizeRejection? = null) = synchronized(mutationLock) {
        if (ids.isEmpty()) return@synchronized
        if (persistence is RoomUploadDiagnosticsPersistence) {
            persistence.quarantineMalformed(ids, reason)
        } else {
            persistence.save(persistence.load().map {
                if (it.id in ids) it.settled(DiagnosticDeliveryState.QUARANTINED) else it
            })
        }
    }

    fun toWireEvents(buckets: List<LocalUploadIssueBucket>): List<AndroidUploadDiagnosticEvent> =
        buckets.mapNotNull { bucket ->
            runCatching {
                val storedHoldReason = AndroidCaptureHoldReason.entries.firstOrNull { it.name == bucket.issue }
                val holdReason = storedHoldReason?.takeIf {
                    it == AndroidCaptureHoldReason.ORIGINAL_AUTHORIZATION_MISSING || it == AndroidCaptureHoldReason.SERVER_REFUSED_CAPTURE
                }
                AndroidUploadDiagnosticEvent(
                    id = bucket.id, day = LocalDate.parse(bucket.day),
                    moduleFamily = bucket.moduleFamily, issueCode = if (storedHoldReason == null) bucket.issue
                        else LocalOperationalIssue.SAMPLE_QUARANTINED.name,
                    count = bucket.count,
                    firstOccurredAt = OffsetDateTime.parse(bucket.firstOccurredAt),
                    lastOccurredAt = OffsetDateTime.parse(bucket.lastOccurredAt),
                    httpStatus = bucket.httpStatus, errorType = bucket.errorType, captureHoldReason = holdReason,
                    exitReason = bucket.detail?.exitReason,
                    appVersionBefore = bucket.detail?.appVersionBefore,
                    appVersionAfter = bucket.detail?.appVersionAfter,
                    readWindowStart = bucket.detail?.readWindowStart?.let(OffsetDateTime::parse),
                    readWindowEnd = bucket.detail?.readWindowEnd?.let(OffsetDateTime::parse),
                    rowsReturned = bucket.detail?.rowsReturned,
                    standbyBucket = bucket.detail?.standbyBucket,
                    backgroundRestricted = bucket.detail?.backgroundRestricted,
                    promptId = bucket.detail?.promptId,
                    promptOutcome = bucket.detail?.promptOutcome?.let(SharedDevicePromptOutcome::valueOf),
                )
            }.onFailure { Log.w(DIAGNOSTICS_TAG, "Malformed upload diagnostic remains in local history ${bucket.id}", it) }.getOrNull()
        }

    private fun <T> withMutationLease(action: () -> T): T =
        ResearchPersistenceGate.withReadLease { synchronized(mutationLock, action) }

    companion object {
        private val mutationLock = Any()
        private const val MAX_UPLOAD_BATCH = 500
        fun of(context: Context): LocalUploadDiagnosticsStore =
            LocalUploadDiagnosticsStore(RoomUploadDiagnosticsPersistence(context.applicationContext))
    }
}

private fun uploadFailureCause(error: Exception): Throwable =
    generateSequence<Throwable>(error) { it.cause }.firstOrNull { it is IOException } ?: error

/** A failed or dropped connection, however the API proxy wrapped it; the run is retried. */
internal fun isTransportFailure(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.any { it is IOException }

/** The diagnostics family each uploaded queue reports under. */
internal fun uploadFamily(table: UploadQueueTable): LocalUploadModuleFamily = when (table) {
    UploadQueueTable.USAGE -> LocalUploadModuleFamily.USAGE_LIFECYCLE
    UploadQueueTable.SENSOR -> LocalUploadModuleFamily.SENSOR
    UploadQueueTable.INTERACTION -> LocalUploadModuleFamily.INTERACTION
    UploadQueueTable.BATTERY -> LocalUploadModuleFamily.BATTERY
    UploadQueueTable.CONNECTIVITY_STATE -> LocalUploadModuleFamily.CONNECTIVITY
    UploadQueueTable.DEVICE_SETTINGS -> LocalUploadModuleFamily.DEVICE_SETTINGS
    UploadQueueTable.APP_NETWORK_USAGE -> LocalUploadModuleFamily.APP_NETWORK
    UploadQueueTable.SLEEP -> LocalUploadModuleFamily.SLEEP
    UploadQueueTable.ACTIVITY_RECOGNITION -> LocalUploadModuleFamily.ACTIVITY_RECOGNITION
    UploadQueueTable.AUDIO_ACTIVITY -> LocalUploadModuleFamily.AUDIO_ACTIVITY
    UploadQueueTable.AUDIO_CONTENT -> LocalUploadModuleFamily.AUDIO_CONTENT
    UploadQueueTable.NOTIFICATION_ACTIVITY -> LocalUploadModuleFamily.NOTIFICATION
    UploadQueueTable.HEALTH_CONNECT -> LocalUploadModuleFamily.HEALTH
    UploadQueueTable.SYSTEM_EVENTS, UploadQueueTable.IN_APP_SECTIONS -> LocalUploadModuleFamily.USAGE_LIFECYCLE
    UploadQueueTable.NOTIFICATIONS -> LocalUploadModuleFamily.NOTIFICATION
    UploadQueueTable.SHARED_DEVICE_USE -> LocalUploadModuleFamily.SHARED_DEVICE_USE
    UploadQueueTable.DIAGNOSTICS, UploadQueueTable.QUARANTINE -> error("${table.name} is not uploaded as a queue")
}

internal fun classifyUploadFailure(error: Exception, httpStatus: Int? = null): UploadFailureIssue {
    val cause = uploadFailureCause(error)
    return when {
        httpStatus != null && httpStatus >= 500 -> UploadFailureIssue.HTTP_SERVER_ERROR
        httpStatus != null -> UploadFailureIssue.HTTP_CLIENT_ERROR
        cause is SocketTimeoutException -> UploadFailureIssue.TIMEOUT
        cause is UnknownHostException -> UploadFailureIssue.DNS_FAILURE
        cause is SSLException -> UploadFailureIssue.TLS_FAILURE
        cause is ConnectException -> UploadFailureIssue.CONNECTION_FAILURE
        else -> UploadFailureIssue.UPLOAD_FAILURE
    }
}

internal fun uploadHttpStatus(error: Throwable): Int? = when (error) {
    is ChronicleCallException -> error.code
    is HttpException -> error.code()
    else -> null
}

/** The `code` of the server's ApiError body, which names a refusal the phone acts on; null when there is none. */
internal fun serverErrorCode(error: Throwable): String? = serverErrorCode(serverErrorBody(error))

/** The body of a refused call; an [HttpException]'s body can be read once, so read it here and parse the text. */
internal fun serverErrorBody(error: Throwable): String? = when (error) {
    is ChronicleCallException -> error.body
    is HttpException -> error.response()?.errorBody()?.string()
    else -> null
}

internal fun serverErrorCode(body: String?): String? =
    body?.let { runCatching { JSONObject(it).optString("code").ifEmpty { null } }.getOrNull() }

internal fun isDecisionUnknown(status: Int, body: String?): Boolean {
    if (status != 400 || body == null) return false
    val problem = runCatching { JSONObject(body) }.getOrNull() ?: return false
    return problem.opt("status") == status && problem.opt("type") == UploadLimits.DECISION_UNKNOWN_TYPE
}

/**
 * The rows a 400 `UPLOAD_ROW_REJECTED` names (`rejectedRows`, sensor-rejection contract of 2026-12-02), each with the
 * quarantine reason that keeps the server's code and differing field: `UPLOAD_REJECTED:CONTENT_DIFFERS:values`. Null
 * when the body names no rows or any entry is malformed, so the caller splits the batch as for an unnamed refusal.
 */
internal fun rejectedUploadRows(body: String?, orderedIds: List<String> = emptyList()): List<Pair<String, String>>? {
    val rows = body?.let { runCatching { JSONObject(it).optJSONArray("rejectedRows") }.getOrNull() } ?: return null
    return (0 until rows.length()).map { index ->
        val row = rows.optJSONObject(index) ?: return null
        val id = (row.opt("id") as? String)?.takeIf { it.isNotBlank() }
        val position = row.opt("index").takeUnless { row.isNull("index") }
        val resolved = if (position == null) id ?: return null else {
            require(id == null && position is Int)
            requireNotNull(orderedIds.getOrNull(position))
        }
        // A reason this build does not know yet (the server adds them) is kept as the server spelled it.
        val reason = row.optString("reason").takeIf { it.isRefusalToken() && it.all { c -> c.isUpperCase() || c == '_' } }
            ?: UNRECOGNIZED_REFUSAL
        val field = row.optString("field").takeIf { it.isRefusalToken() && it.all { c -> c.isLetterOrDigit() || c == '_' } }
        resolved to listOfNotNull(UPLOAD_REJECTED_REASON, reason, field).joinToString(":")
    }.also { require(it.distinctBy { row -> row.first }.size == it.size) }
}

private fun String.isRefusalToken() = isNotEmpty() && length <= MAX_REFUSAL_TOKEN_LENGTH

private const val MAX_REFUSAL_TOKEN_LENGTH = 40
private const val UNRECOGNIZED_REFUSAL = "UNRECOGNIZED"

/**
 * Refusals a later server release still cannot accept by design: a row captured before the participant's erasure cutoff
 * stays on the phone and is never sent again.
 */
internal val REFUSALS_KEPT_ASIDE = listOf("$UPLOAD_REJECTED_REASON:BEFORE_ERASURE_CUTOFF")

private fun UploadServerEntity.enrolledAs(study: String?, participant: String?): Boolean =
    studyId == study && participantId == participant && sourceRandomDeviceId.isNotBlank()

private class RoomUploadDiagnosticsPersistence(context: Context) : LocalUploadDiagnosticsPersistence {
    private val context = context.applicationContext
    private val prefs: SharedPreferences = EncryptedPrefsHelper.getEncryptedPrefs(context)
    private val db = ChronicleDb.getInstance(context)
    private val expectedServer: UploadServerEntity? = onIo {
        db.uploadServerDao().getConfiguredServer()
    }
    private val owner: Owner? = onIo {
        val server = expectedServer
        val study = prefs.getString(STUDY_ID, null)
        val participant = prefs.getString(PARTICIPANT_ID, null)
        if (server != null && server.enrolledAs(study, participant)) {
            Owner(server.studyId, server.participantId, server.sourceRandomDeviceId, "${server.id}:${server.createdAt}")
        } else if (!study.isNullOrBlank() && !participant.isNullOrBlank()) {
            // Keep unattributed failures locally; never upload them as a later device.
            Owner(study, participant, "", "UNBOUND:$study:$participant")
        } else null
    }

    override fun load(): List<LocalUploadIssueBucket> = onIo {
        val scope = owner ?: return@onIo emptyList()
        db.uploadDiagnosticDao().forEnrollment(scope.study, scope.participant, scope.device, scope.epoch)
            .map { it.toBucket() }
    }

    fun recent(cutoff: String, today: String): List<LocalUploadIssueBucket> = onIo {
        val scope = owner ?: return@onIo emptyList()
        db.uploadDiagnosticDao().recent(scope.study, scope.participant, scope.device, scope.epoch, cutoff, today)
            .map { it.toBucket() }
    }

    fun record(occurrence: LocalUploadIssueBucket, dropped: AndroidCollectionSource?) = writeIfCurrentOwner {
        val scope = owner ?: return@writeIfCurrentOwner save(listOf(occurrence))
        if (dropped == null || scope.device.isEmpty()) return@writeIfCurrentOwner db.uploadDiagnosticDao().upsert(occurrence.toEntity(scope))
        db.runInTransaction {
            if (db.uploadDiagnosticDao().insertIfAbsent(occurrence.toEntity(scope)) == -1L) return@runInTransaction
            val at = OffsetDateTime.parse(occurrence.firstOccurredAt).withOffsetSameInstant(ZoneOffset.UTC)
            val key = "dropped:${scope.epoch}:${at.toLocalDate()}:${dropped.id}"
            val dao = db.lifecycleStateDao()
            val total = Math.addExact(dao.get(key)?.value?.toLong() ?: 0L, occurrence.count.toLong())
            dao.upsert(LifecycleStateEntity(key, total.toString(), at.toInstant().toEpochMilli()))
        }
    }

    fun recordOnce(bucket: LocalUploadIssueBucket, ownerScope: String? = null) = writeIfCurrentOwner {
        val scope = owner ?: return@writeIfCurrentOwner
        if (ownerScope != null && ownerScope != "${scope.study}:${scope.participant}") return@writeIfCurrentOwner
        db.uploadDiagnosticDao().insertIfAbsent(bucket.toEntity(scope))
    }

    fun unreportedOversizedRows(): List<QuarantinedQueueRow> = onIo {
        val scope = owner ?: return@onIo emptyList()
        db.localDataQuarantineDao().unreportedOversizedRows(scope.study, scope.participant, scope.device,
            UploadSizeRejection.PERSISTED_ROW_EXCEEDS_PAYLOAD_BUDGET.name)
    }

    private fun ownerStillEnrolled(): Boolean =
        owner?.study == prefs.getString(STUDY_ID, null) && owner?.participant == prefs.getString(PARTICIPANT_ID, null)

    /** The configured server is still the one this store was opened for, or there is still none. */
    private fun serverStillExpected(current: UploadServerEntity?): Boolean {
        val expected = expectedServer ?: return current == null
        if (current == null) return false
        val sameRow = current.id == expected.id && current.createdAt == expected.createdAt
        val sameEnrollment = current.studyId == expected.studyId && current.participantId == expected.participantId
        return sameRow && sameEnrollment && current.sourceRandomDeviceId == expected.sourceRandomDeviceId
    }

    private fun writeIfCurrentOwner(action: () -> Unit) {
        // Acquire on the caller so an existing lease can re-enter ahead of a queued stop.
        ResearchPersistenceGate.withReadLease {
            onIo {
                // A hard stop cleared this queue; nothing recorded after it may wait to upload.
                if (!db.diagnosticsAllowed() || CollectionHardStop.applies(context) || !ownerStillEnrolled()) return@onIo
                if (!serverStillExpected(db.uploadServerDao().getConfiguredServer())) return@onIo
                action()
            }
        }
    }

    fun pending(): List<LocalUploadIssueBucket> = onIo {
        val scope = owner ?: return@onIo emptyList()
        db.uploadDiagnosticDao().pending(scope.study, scope.participant, scope.device, scope.epoch).map { it.toBucket() }
    }

    fun settle(outcomes: Map<String, DiagnosticDeliveryState>, backup: BackupResponse?) = onIo {
        val scope = owner ?: return@onIo
        db.runInTransaction {
            val delivered = outcomes.filterValues { it == DiagnosticDeliveryState.DELIVERED }.keys
            if (expectedServer != null && delivered.isNotEmpty()) {
                val holds = BackupHolds(db, expectedServer)
                if (holds.observe(backup, upload = true)) {
                    db.uploadDiagnosticDao().byIds(delivered).forEach { row ->
                        check(row.enrollmentEpoch == scope.epoch)
                        val key = "DIAGNOSTICS:${row.id}"
                        holds.save(BackupRow(key, key, 0, listOf(AndroidCollectionSource.UPLOAD_DIAGNOSTICS)),
                            row.firstOccurredAt, serializeMalformedRow(row),
                            null, null, checkNotNull(backup))
                    }
                    holds.settle()
                }
            }
            outcomes.entries.groupBy({ it.value }, { it.key }).forEach { (outcome, ids) ->
                db.uploadDiagnosticDao().settle(ids.toSet(), outcome, scope.study, scope.participant, scope.device, scope.epoch)
            }
        }
    }

    fun quarantineMalformed(ids: Set<String>, reason: UploadSizeRejection? = null) = onIo {
        val scope = owner ?: return@onIo
        db.runInTransaction {
            db.uploadDiagnosticDao().byIds(ids).forEach { row ->
                if (!scope.owns(row)) return@forEach
                val now = OffsetDateTime.now()
                val inserted = db.localDataQuarantineDao().insert(LocalDataQuarantineEntity(
                    id = "upload_diagnostics:${row.id}", sourceTable = "upload_diagnostics",
                    sourceId = row.id, studyId = scope.study, participantId = scope.participant,
                    randomDeviceId = scope.device, rawData = JsonSerializer.toJson(row.toBucket()).toByteArray(),
                    reason = reason?.name ?: LocalOperationalIssue.SAMPLE_QUARANTINED.name, createdAt = now.toString(),
                ))
                db.uploadDiagnosticDao().upsert(row.settled(DiagnosticDeliveryState.QUARANTINED))
                if (inserted != -1L) {
                    db.uploadDiagnosticDao().upsert(UploadDiagnosticEntity(
                        id = UUID.randomUUID().toString(), studyId = scope.study,
                        participantId = scope.participant, randomDeviceId = scope.device,
                        enrollmentEpoch = scope.epoch, day = LocalDate.now().toString(),
                        moduleFamily = LocalUploadModuleFamily.LOCAL_STORE.name,
                        issueCode = LocalOperationalIssue.SAMPLE_QUARANTINED.name,
                        count = 1, firstOccurredAt = now.toString(), lastOccurredAt = now.toString(),
                        httpStatus = null, errorType = null,
                    ))
                }
            }
        }
    }

    override fun save(buckets: List<LocalUploadIssueBucket>) = onIo {
        val scope = owner
        if (scope == null) {
            // A pre-enrollment diagnostic cannot be attributed to a participant. Retain its
            // redacted bucket in encrypted quarantine instead of silently losing it.
            buckets.forEach { bucket ->
                db.localDataQuarantineDao().insert(LocalDataQuarantineEntity(
                    id = bucket.id, sourceTable = "unowned_upload_diagnostics", sourceId = bucket.id,
                    studyId = null, participantId = null, randomDeviceId = null,
                    rawData = JsonSerializer.toJson(bucket).toByteArray(), reason = "UNKNOWN_OWNER",
                    createdAt = OffsetDateTime.now().toString(),
                ))
            }
            return@onIo
        }
        db.runInTransaction {
            buckets.forEach { db.uploadDiagnosticDao().upsert(it.toEntity(scope)) }
        }
    }

    override fun clear() = onIo {
        val scope = owner
        db.runInTransaction {
            if (scope != null) {
                db.uploadDiagnosticDao().eraseEnrollment(scope.study, scope.participant)
                db.localDataQuarantineDao().eraseEnrollment(scope.study, scope.participant)
            }
        }
    }

    private inline fun <T> onIo(crossinline action: () -> T): T =
        if (db.inTransaction()) action()
        else runBlocking(Dispatchers.IO) { action() }
    private data class Owner(val study: String, val participant: String, val device: String, val epoch: String) {
        fun owns(row: UploadDiagnosticEntity): Boolean {
            val sameEnrollment = row.studyId == study && row.participantId == participant
            return sameEnrollment && row.randomDeviceId == device && row.enrollmentEpoch == epoch
        }
    }
    private fun LocalUploadIssueBucket.toEntity(scope: Owner) = UploadDiagnosticEntity(
        id, scope.study, scope.participant, scope.device, scope.epoch, day, moduleFamily,
        issue, count, firstOccurredAt, lastOccurredAt, httpStatus, errorType, deliveryState, detail = detail,
    )
    private fun UploadDiagnosticEntity.toBucket() = LocalUploadIssueBucket(
        day, moduleFamily, issueCode, count, id, firstOccurredAt, lastOccurredAt,
        httpStatus, errorType, deliveryState, detail,
    )
}
