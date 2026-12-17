package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.api.ChronicleStudyApi
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UNKNOWN_DECISION_PREFIX
import com.openlattice.chronicle.storage.UploadServerEntity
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
    for ((key, link) in pending) {
        if (stopped()) return
        val sequence = key.removePrefix(prefix).toLongOrNull()?.takeIf { it > 0 } ?: continue
        val original = link.originalHoldLink()
        val capture = original.substringBefore(':').toIntOrNull()?.takeIf { it > 0 } ?: continue
        val attempt = "$capture:attempt:${UUID.randomUUID()}:$original"
        val proof = runInTransaction<HeldDecisionReceipt?> {
            val hold = lifecycleStateDao().get(key) ?: return@runInTransaction null
            if (hold.value != link || !activePeer(server)) return@runInTransaction null
            val proof = heldDecisionReceipt(server, capture, sequence) ?: return@runInTransaction null
            lifecycleStateDao().upsert(hold.copy(value = attempt))
            proof
        } ?: continue
        val body = JSONObject().put("settingsVersion", proof.version).put("decisionSeq", sequence).put("receipt", proof.receipt)
            .toString().toRequestBody("application/json".toMediaType())
        val restoration = try {
            BackupResponse.readRestoration(proof.version, sequence, proof.receipt) {
                api.restoreCollectionAck(UUID.fromString(server.studyId), server.participantId,
                    server.sourceRandomDeviceId, credential, body)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: InterruptedException) {
            throw error
        } catch (error: Exception) {
            // Never report request or response contents. Retry on the next enrolled upload.
            when (uploadHttpStatus(error)) {
                401, 403, 410 -> { refreshStatus(); return }
                400 -> continue
                else -> return
            }
        }
        if (restoration == null) continue
        runInTransaction {
            if (stopped()) return@runInTransaction
            val hold = lifecycleStateDao().get(key) ?: return@runInTransaction
            if (hold.value != attempt || !activePeer(server)) return@runInTransaction
            val current = heldDecisionReceipt(server, capture, sequence) ?: return@runInTransaction
            if (current.version != proof.version || current.receipt != proof.receipt) return@runInTransaction
            if (restoration == Restoration.PRESENTED) {
                lifecycleStateDao().upsert(hold.copy(value = "restored:$original"))
            } else if (decisionDelivered(server, capture, sequence)) {
                // Enable ordinary retries only. The proof is not an upload acknowledgment or a backup.
                BackupHolds(this, server).retryDecision(sequence)
                lifecycleStateDao().delete(key)
            }
        }
    }
}
