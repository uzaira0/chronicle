package com.openlattice.chronicle.services.upload

import androidx.sqlite.db.SupportSQLiteDatabase
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidReleaseDiagnostics
import com.openlattice.chronicle.collection.state.CollectionLoopStore.Companion.toStateOrNull
import com.openlattice.chronicle.collection.UploadLossCount
import com.openlattice.chronicle.collection.UploadReleaseSpan
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.UploadServerEntity
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

// Stored positions are padded for lexical ordering. PostgreSQL uses canonical unpadded hex.
private fun wireMark(mark: String) = mark.split('/').joinToString("/") { it.trimStart('0').ifEmpty { "0" } }

/** One durable subtotal per terminal reason. Payloads and event identifiers never enter these counters. */
internal fun ChronicleDb.recordDeletions(server: UploadServerEntity, counts: Map<Pair<String, String>, Int>) {
    // A required sibling can trigger this erasure. Only count it with diagnostics consent.
    if (collectionModuleStateDao().get(AndroidCollectionSource.UPLOAD_DIAGNOSTICS.id)
            ?.toStateOrNull()?.collectsWhenEnrolled != true) return
    val now = Instant.now()
    val day = now.atOffset(ZoneOffset.UTC).toLocalDate()
    val state = lifecycleStateDao()
    counts.forEach { (key, count) ->
        val (source, reason) = key
        val name = "deleted:${server.backupDestination}:$day:$source:$reason"
        val total = Math.addExact(state.get(name)?.value?.toLong() ?: 0L, count.toLong())
        state.upsert(LifecycleStateEntity(name, total.toString(), now.toEpochMilli()))
    }
}

/** Reads `day, source, total` rows. Each increment advances both the cumulative total and its sequence. */
private fun SupportSQLiteDatabase.lossCounts(sql: String, args: Array<out Any?>, reason: String): List<UploadLossCount> =
    query(sql, args).use { rows ->
        buildList {
            while (rows.moveToNext()) {
                val total = rows.getLong(2)
                add(UploadLossCount(LocalDate.parse(rows.getString(0)), rows.getString(1), reason, total, total))
            }
        }
    }

internal fun ChronicleDb.pendingReleases(server: UploadServerEntity): AndroidReleaseDiagnostics? =
    runInTransaction<AndroidReleaseDiagnostics?> {
        val sql = openHelper.readableDatabase
        val args = arrayOf(server.backupDestination)
        val counts = sql.lossCounts("""SELECT r.day,r.source,r.releasedUnconfirmed
            FROM release_count r JOIN backup_status s USING(destination)
            LEFT JOIN lifecycle_state a ON a.key='release-count:' || r.destination || ':' || r.source || ':' || r.day
            WHERE r.destination=? AND a.value IS NOT (s.lineage || ':' || r.releasedUnconfirmed)
            ORDER BY r.day,r.rowid LIMIT 500""", args, "released_unconfirmed")
        // The date and source follow the exact enrollment prefix in each durable dropped counter.
        val prefix = "dropped:${server.backupDestination}:"
        val drops = sql.lossCounts("""SELECT substr(d.key,?,10),substr(d.key,?),d.value
            FROM lifecycle_state d LEFT JOIN backup_status s ON s.destination=?
            LEFT JOIN lifecycle_state a ON a.key='confirmed:' || d.key
            WHERE d.key GLOB ? AND (a.value IS NULL OR a.value != (s.lineage || ':' || d.value))
            ORDER BY d.key LIMIT 500""", arrayOf<Any?>(prefix.length + 1, prefix.length + 12,
            server.backupDestination, "$prefix*"), "dropped")
        // The diagnostics contract has one "deleted" category. Sum its local per-reason subtotals
        // before checking the cumulative receipt so a late confirmation cannot hide a newer deletion.
        val deletedPrefix = "deleted:${server.backupDestination}:"
        val deleted = sql.lossCounts("""WITH subtotals AS (
                SELECT substr(key,?,10) AS day,substr(key,?) AS detail,CAST(value AS INTEGER) AS n
                FROM lifecycle_state WHERE key GLOB ?
            ), totals AS (
                SELECT day,substr(detail,1,instr(detail,':')-1) AS source,SUM(n) AS n FROM subtotals GROUP BY day,source
            )
            SELECT t.day,t.source,t.n FROM totals t LEFT JOIN backup_status s ON s.destination=?
            LEFT JOIN lifecycle_state a ON a.key='confirmed:' || ? || t.day || ':' || t.source
            WHERE a.value IS NULL OR a.value IS NOT (s.lineage || ':' || t.n)
            ORDER BY t.day,t.source LIMIT 500""", arrayOf<Any?>(deletedPrefix.length + 1, deletedPrefix.length + 12,
            "$deletedPrefix*", server.backupDestination, deletedPrefix), "deleted")
        val spans = sql.query("""SELECT r.id,r.firstCapture,r.lastCapture,r.source,r.count,r.accepted,r.lineage,r.boundary
            FROM release_span r JOIN backup_status s USING(destination)
            LEFT JOIN lifecycle_state a ON a.key='release-span:' || r.id
            WHERE r.destination=? AND (a.value IS NULL OR (a.value!='discarded' AND a.value NOT GLOB s.lineage || ':*'))
            ORDER BY r.rowid LIMIT 500""", args).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    val id = UUID.fromString(rows.getString(0))
                    val (system, timeline) = rows.getString(6).split(':')
                    add(UploadReleaseSpan(id, Instant.ofEpochMilli(id.mostSignificantBits ushr 16).atOffset(ZoneOffset.UTC),
                        OffsetDateTime.parse(rows.getString(1)), OffsetDateTime.parse(rows.getString(2)),
                        rows.getString(3), rows.getInt(4), wireMark(rows.getString(5)), system, timeline.toInt(),
                        // A zero local floor means no covered WAL yet. The optional wire mark must be positive.
                        rows.getString(7)?.let(::wireMark)?.takeUnless { it == "0/0" }))
                }
            }
        }
        val losses = counts + drops + deleted
        if (losses.isEmpty() && spans.isEmpty()) null else AndroidReleaseDiagnostics(losses, spans)
    }

internal fun ChronicleDb.confirmReleases(server: UploadServerEntity, batch: AndroidReleaseDiagnostics,
                                        receipt: UploadReceipt, backup: BackupResponse?) = runInTransaction {
    check(uploadServerDao().getConfiguredServer() == server)
    require(receipt.settingsVersion == 0)
    receipt.validateSubmitted(batch.releaseSpans.mapTo(linkedSetOf()) { it.id })
    val holds = BackupHolds(this, server)
    check(holds.observe(backup, upload = true))
    val lineage = checkNotNull(backup?.lineage)
    val now = System.currentTimeMillis()
    val dao = lifecycleStateDao()
    // Preserve refused reports locally without re-sending or counting them as another loss.
    for (span in batch.releaseSpans) {
        val value = if (span.id in receipt.acceptedIds) "$lineage:${backup.accepted}" else "discarded"
        dao.upsert(LifecycleStateEntity("release-span:${span.id}", value, now))
    }
    for (row in batch.lossCounts) {
        val key = if (row.reason == "dropped" || row.reason == "deleted") {
            "confirmed:${row.reason}:${server.backupDestination}:${row.day}:${row.source}"
        } else {
            "release-count:${server.backupDestination}:${row.source}:${row.day}"
        }
        dao.upsert(LifecycleStateEntity(key, "$lineage:${row.counterSequence}", now))
    }
    holds.settle()
}
