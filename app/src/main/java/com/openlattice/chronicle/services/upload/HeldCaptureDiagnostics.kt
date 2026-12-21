package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.collection.AndroidCaptureHoldReason
import com.openlattice.chronicle.collection.state.AMBIGUOUS_CAPTURE_CLOCK
import com.openlattice.chronicle.collection.state.ResearchErasureFence
import com.openlattice.chronicle.storage.APPLIED_DECISION_PREFIX
import com.openlattice.chronicle.storage.DECISION_RECEIPT_PREFIX
import com.openlattice.chronicle.storage.DECISION_SEQ_KEY
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.DELIVERED_DECISION_PREFIX
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.UNKNOWN_DECISION_PREFIX
import com.openlattice.chronicle.storage.UploadDiagnosticEntity
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import java.time.OffsetDateTime
import java.util.UUID
import org.json.JSONArray

private fun UploadServerEntity.appliedKey(version: Int, sequence: Long) =
    "$APPLIED_DECISION_PREFIX$backupDestination:$version:$sequence"

// The server judges the captured revision independently of the revision where the decision was made.
internal fun ChronicleDb.bindAppliedSettings(server: UploadServerEntity, previous: Int?, version: Int) {
    if (previous == null || previous <= 0 || version <= previous) return
    val dao = lifecycleStateDao()
    val sequence = dao.get(DECISION_SEQ_KEY)?.value?.toLong() ?: return
    val original = dao.get(server.appliedKey(previous, sequence))?.value ?: previous.toString()
    dao.upsert(LifecycleStateEntity(server.appliedKey(version, sequence), original, System.currentTimeMillis()))
}

private fun UploadServerEntity.deliveryKey(version: Int, sequence: Long) =
    "$DELIVERED_DECISION_PREFIX$backupDestination:$version:$sequence"

private fun UploadServerEntity.deliveryOwner() = "${ResearchErasureFence.enrollmentKey(this)}:$url"

private fun UploadServerEntity.receiptKey(version: Int, sequence: Long) =
    "$DECISION_RECEIPT_PREFIX$backupDestination:$version:$sequence"

// The opaque receipt survives loss of the delivery mark. Neither a legacy OK nor a new token clears a hold.
internal fun ChronicleDb.recordDecisionDelivery(server: UploadServerEntity, version: Int, sequence: Long, receipt: String? = null) {
    require(version > 0 && sequence > 0)
    val owner = server.deliveryOwner()
    check(uploadServerDao().getById(server.id)?.deliveryOwner() == owner)
    val now = System.currentTimeMillis()
    if (receipt != null) {
        lifecycleStateDao().upsert(LifecycleStateEntity(server.receiptKey(version, sequence), receipt, now))
    }
    lifecycleStateDao().upsert(LifecycleStateEntity(server.deliveryKey(version, sequence), owner, now))
}

// A single signed receipt may exceed Android's CursorWindow. Keep each read bounded.
internal fun ChronicleDb.decisionReceipt(server: UploadServerEntity, version: Int, sequence: Long): String? {
    if (uploadServerDao().getById(server.id)?.deliveryOwner() != server.deliveryOwner()) return null
    val key = server.receiptKey(version, sequence)
    val token = StringBuilder()
    val page = 256 * 1024
    do {
        val chunk = openHelper.readableDatabase.query("SELECT substr(value,?,?) FROM lifecycle_state WHERE key=?",
            arrayOf<Any?>(token.length + 1, page, key)).use { if (it.moveToFirst()) it.getString(0) else return null }
        token.append(chunk)
    } while (chunk.length == page)
    return token.toString()
}

private fun ChronicleDb.decisionVersion(server: UploadServerEntity, version: Int, sequence: Long) =
    lifecycleStateDao().get(server.appliedKey(version, sequence))?.value?.toInt() ?: version

internal fun ChronicleDb.decisionDelivered(server: UploadServerEntity, version: Int, sequence: Long): Boolean {
    val original = decisionVersion(server, version, sequence)
    return lifecycleStateDao().get(server.deliveryKey(original, sequence))?.value == server.deliveryOwner()
}

// A settings-only change can still cite the refused decision. Hold that sequence across revisions.
private fun UploadServerEntity.holdKey(sequence: Long) =
    "$UNKNOWN_DECISION_PREFIX$backupDestination:$sequence"

internal fun ChronicleDb.decisionHeld(server: UploadServerEntity, version: Int?, sequence: Long?) =
    version != null && sequence != null && lifecycleStateDao().get(server.holdKey(sequence)) != null

private fun UploadServerEntity.receiptLink(version: Int, original: Int, sequence: Long) =
    "$version:${receiptKey(original, sequence)}:${deliveryOwner()}"

// Include a new attempt id on every request, even when a crashed worker left an earlier claim behind.
private val attemptPrefix = Regex("^[0-9]+:attempt:[0-9a-f-]{36}:")
internal fun String.originalHoldLink() = removePrefix("restored:").replaceFirst(attemptPrefix, "")

internal class HeldDecisionReceipt(val version: Int, val receipt: String)

internal fun ChronicleDb.heldDecisionReceipt(server: UploadServerEntity, version: Int, sequence: Long): HeldDecisionReceipt? =
    runInTransaction<HeldDecisionReceipt?> {
        val original = decisionVersion(server, version, sequence)
        val link = lifecycleStateDao().get(server.holdKey(sequence))?.value?.originalHoldLink()
        if (original <= 0 || link != server.receiptLink(version, original, sequence)) return@runInTransaction null
        decisionReceipt(server, original, sequence)?.let { HeldDecisionReceipt(original, it) }
    }

// Keep the original bytes in their queues. A successful ack retry or backup mark cannot release this hold.
internal fun ChronicleDb.holdUnknownDecision(server: UploadServerEntity, version: Int, sequence: Long) {
    runInTransaction {
        val current = uploadServerDao().getById(server.id) ?: return@runInTransaction
        if (current.backupDestination != server.backupDestination) return@runInTransaction
        val existing = lifecycleStateDao().get(server.holdKey(sequence))
        if (existing != null) {
            // Invalidate any outstanding response without replacing the original revision or counting it twice.
            lifecycleStateDao().upsert(existing.copy(value = existing.value.originalHoldLink()))
            return@runInTransaction
        }
        val now = OffsetDateTime.now()
        // Persist the hold without reading a potentially multi-megabyte receipt.
        val original = decisionVersion(server, version, sequence)
        val hasReceipt = current.deliveryOwner() == server.deliveryOwner() &&
            openHelper.readableDatabase.query("SELECT 1 FROM lifecycle_state WHERE key=?",
                arrayOf<Any?>(server.receiptKey(original, sequence))).use { it.moveToFirst() }
        val value = if (hasReceipt) server.receiptLink(version, original, sequence) else version.toString()
        lifecycleStateDao().upsert(LifecycleStateEntity(server.holdKey(sequence), value, now.toInstant().toEpochMilli()))
        val count = decisionCaptureCount(server, sequence)
        if (count > 0) recordHeldCount(server, AndroidCaptureHoldReason.ORIGINAL_AUTHORIZATION_MISSING.name, count, now)
    }
}

private fun ChronicleDb.decisionCaptureCount(server: UploadServerEntity, sequence: Long): Int {
    val sql = openHelper.readableDatabase
    val args = arrayOf<Any?>(sequence)
    val samples = sql.query("""SELECT count(*) FROM upload_queue_evidence
        WHERE decisionSeq=? AND payloadType NOT IN ('USAGE','QUARANTINE')""", args)
        .use { it.moveToFirst(); it.getInt(0) }
    val copies = sql.query("""SELECT count(*) FROM backup_copy WHERE destination=?
        AND decisionSeq=? AND queueKey NOT GLOB 'ACK:*' AND queueKey NOT GLOB 'DIAGNOSTICS:*'""",
        arrayOf<Any?>(server.backupDestination, sequence)).use { it.moveToFirst(); it.getInt(0) }
    // A physical usage queue entry can contain many captures.
    return sql.query("""SELECT q.data FROM dataQueue q JOIN upload_queue_evidence e
        ON e.payloadType='USAGE' AND e.rowId=q.writeTimestamp || ':' || q.id
        WHERE e.decisionSeq=?""", args).use { rows ->
        var total = samples + copies
        while (rows.moveToNext()) {
            total += runCatching { JSONArray(rows.getBlob(0).toString(Charsets.UTF_8)).length() }.getOrDefault(1)
        }
        total
    }
}

internal fun heldCaptureCounts(db: ChronicleDb, server: UploadServerEntity): Map<String, Int> {
    val counts = quarantinedCounts(db, server).toMutableMap()
    val unresolved = db.sensorCutoffCount(server)
    if (unresolved > 0) counts[CUTOFF_UNRESOLVED] = unresolved
    val prefix = "$UNKNOWN_DECISION_PREFIX${server.backupDestination}:"
    db.openHelper.readableDatabase.query("SELECT substr(key,?) FROM lifecycle_state WHERE key GLOB ?",
        arrayOf<Any?>(prefix.length + 1, "$prefix*")).use { keys ->
        while (keys.moveToNext()) {
            val count = db.decisionCaptureCount(server, keys.getString(0).toLong())
            val reason = AndroidCaptureHoldReason.ORIGINAL_AUTHORIZATION_MISSING.name
            if (count > 0) counts[reason] = (counts[reason] ?: 0) + count
        }
    }
    return counts
}

private fun quarantinedCounts(db: ChronicleDb, server: UploadServerEntity): Map<String, Int> =
    db.localDataQuarantineDao().captureHoldCounts(server.studyId, server.participantId, server.sourceRandomDeviceId,
        "${server.id}:${server.createdAt}:", listOf(SERVER_DISCARDED_CAPTURE, AMBIGUOUS_CAPTURE_CLOCK))
        .groupingBy { captureHoldReason(it.reason, it.hasOriginalAuthorization)?.name ?: it.reason }
        .fold(0) { total, group -> total + group.count }

internal fun captureHoldReason(reason: String, hasOriginalAuthorization: Boolean): AndroidCaptureHoldReason? = when (reason.substringBefore(':')) {
    SERVER_DISCARDED_CAPTURE -> if (hasOriginalAuthorization) AndroidCaptureHoldReason.SERVER_REFUSED_CAPTURE
        else AndroidCaptureHoldReason.ORIGINAL_AUTHORIZATION_MISSING
    else -> null
}

/** Report older holds once, before the first new hold or upload for this enrollment. */
internal fun importHeldCaptureDiagnostics(db: ChronicleDb, server: UploadServerEntity, observedAt: OffsetDateTime) {
    val epoch = "${server.id}:${server.createdAt}"
    val key = "capture_hold_diagnostics:$epoch"
    db.runInTransaction {
        val lifecycle = db.lifecycleStateDao()
        if (lifecycle.get(key) != null) return@runInTransaction
        quarantinedCounts(db, server).forEach { (reason, count) ->
            db.recordHeldCount(server, reason, count, observedAt)
        }
        lifecycle.upsert(LifecycleStateEntity(key, "1", observedAt.toInstant().toEpochMilli()))
    }
}

internal fun ChronicleDb.recordHeldCount(server: UploadServerEntity, reason: String, count: Int, observedAt: OffsetDateTime) {
    if (!diagnosticsAllowed()) return
    uploadDiagnosticDao().upsert(UploadDiagnosticEntity(
        id = UUID.randomUUID().toString(), studyId = server.studyId, participantId = server.participantId,
        randomDeviceId = server.sourceRandomDeviceId, enrollmentEpoch = server.backupDestination, day = observedAt.toLocalDate().toString(),
        moduleFamily = LocalUploadModuleFamily.LOCAL_STORE.name,
        issueCode = if (reason == AMBIGUOUS_CAPTURE_CLOCK) LocalOperationalIssue.SAMPLE_QUARANTINED.name else reason,
        count = count,
        firstOccurredAt = observedAt.toString(), lastOccurredAt = observedAt.toString(), httpStatus = null, errorType = null,
    ))
}

internal fun hasOriginalHeldAuthorization(db: ChronicleDb, id: String): Boolean =
    db.uploadQueueEvidenceDao().get(UploadQueueTable.QUARANTINE.name, listOf(id)).singleOrNull()
        ?.let { it.settingsVersion != null && it.decisionSeq != null } == true
