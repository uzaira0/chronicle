package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.api.ChronicleStudyApi
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UNKNOWN_DECISION_PREFIX
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.utils.recoverCallFailure
import java.util.UUID
import java.util.concurrent.CancellationException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

private fun ChronicleDb.activePeer(server: UploadServerEntity): Boolean {
    val current = uploadServerDao().getById(server.id) ?: return false
    return current.enabled && current.enrollmentSetupComplete && current.apiKey == server.apiKey &&
        current.backupDestination == server.backupDestination && current.url == server.url
}

/** One unresolved hold as snapshotted at the start of a pass. */
private class HeldDecision(val key: String, val link: String, val sequence: Long, val capture: Int, val original: String)

private fun heldDecision(key: String, link: String, prefix: String): HeldDecision? {
    val sequence = key.removePrefix(prefix).toLongOrNull()?.takeIf { it > 0 } ?: return null
    val original = link.originalHoldLink()
    val capture = original.substringBefore(':').toIntOrNull()?.takeIf { it > 0 } ?: return null
    return HeldDecision(key, link, sequence, capture, original)
}

private class HeldDecisionRestorer(
    private val db: ChronicleDb,
    private val server: UploadServerEntity,
    private val api: ChronicleStudyApi,
    private val credential: String,
    private val stopped: () -> Boolean,
    private val refreshStatus: () -> Unit,
) {
    /** Presents one hold's proof. Returns false when the rest of the pass must wait for the next enrolled upload. */
    fun restore(hold: HeldDecision): Boolean {
        val attempt = "${hold.capture}:attempt:${UUID.randomUUID()}:${hold.original}"
        val proof = claim(hold, attempt) ?: return true
        val body = JSONObject().put("settingsVersion", proof.version).put("decisionSeq", hold.sequence)
            .put("receipt", proof.receipt).toString().toRequestBody("application/json".toMediaType())
        val restoration = recoverCallFailure({
            BackupResponse.readRestoration(proof.version, hold.sequence, proof.receipt) {
                api.restoreCollectionAck(UUID.fromString(server.studyId), server.participantId,
                    server.sourceRandomDeviceId, credential, body)
            }
        }) { error ->
            if (error is CancellationException) throw error
            // Never report request or response contents. Retry on the next enrolled upload.
            return continuesAfter(error)
        }
        if (restoration != null) settle(hold, attempt, proof, restoration)
        return true
    }

    private fun continuesAfter(error: Exception): Boolean = when (uploadHttpStatus(error)) {
        401, 403, 410 -> {
            refreshStatus()
            false
        }
        400 -> true
        else -> false
    }

    private fun claim(hold: HeldDecision, attempt: String): HeldDecisionReceipt? = db.runInTransaction<HeldDecisionReceipt?> {
        val stored = db.lifecycleStateDao().get(hold.key) ?: return@runInTransaction null
        if (stored.value != hold.link || !db.activePeer(server)) return@runInTransaction null
        val proof = db.heldDecisionReceipt(server, hold.capture, hold.sequence) ?: return@runInTransaction null
        db.lifecycleStateDao().upsert(stored.copy(value = attempt))
        proof
    }

    private fun settle(hold: HeldDecision, attempt: String, proof: HeldDecisionReceipt, restoration: Restoration) {
        db.runInTransaction {
            if (stopped()) return@runInTransaction
            val stored = db.lifecycleStateDao().get(hold.key) ?: return@runInTransaction
            if (stored.value != attempt || !db.activePeer(server)) return@runInTransaction
            val current = db.heldDecisionReceipt(server, hold.capture, hold.sequence) ?: return@runInTransaction
            if (current.version != proof.version || current.receipt != proof.receipt) return@runInTransaction
            if (restoration == Restoration.PRESENTED) {
                db.lifecycleStateDao().upsert(stored.copy(value = "restored:${hold.original}"))
            } else if (db.decisionDelivered(server, hold.capture, hold.sequence)) {
                // Enable ordinary retries only. The proof is not an upload acknowledgment or a backup.
                BackupHolds(db, server).retryDecision(hold.sequence)
                db.lifecycleStateDao().delete(hold.key)
            }
        }
    }
}

/** Under the enrolled upload lease, retry unresolved proofs even when no capture is eligible to upload. */
internal fun ChronicleDb.restoreHeldDecisions(
    server: UploadServerEntity,
    api: ChronicleStudyApi,
    stopped: () -> Boolean,
    refreshStatus: () -> Unit,
) {
    val credential = server.apiKey?.takeIf { it.isNotBlank() } ?: return
    val prefix = "$UNKNOWN_DECISION_PREFIX${server.backupDestination}:"
    val sql = openHelper.writableDatabase
    // Snapshot each hold once per pass. A presentation without retry permission may be transient,
    // including a restored: marker persisted by an earlier client.
    val pending = sql.query("""SELECT key, value FROM lifecycle_state
        WHERE key GLOB ? AND (value GLOB '[0-9]*:*' OR value GLOB 'restored:[0-9]*:*')
        ORDER BY CAST(substr(key, ?) AS INTEGER)""",
        arrayOf<Any?>("$prefix*", prefix.length + 1)).use { rows ->
        buildList { while (rows.moveToNext()) add(rows.getString(0) to rows.getString(1)) }
    }
    val restorer = HeldDecisionRestorer(this, server, api, credential, stopped, refreshStatus)
    for ((key, link) in pending) {
        if (stopped()) return
        val hold = heldDecision(key, link, prefix) ?: continue
        if (!restorer.restore(hold)) return
    }
}
