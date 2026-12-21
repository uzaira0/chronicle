package com.openlattice.chronicle.services.upload

import android.content.Context
import androidx.annotation.Keep
import com.openlattice.chronicle.generated.ChronicleHeaders
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.UploadServerEntity
import java.lang.reflect.Type
import java.util.UUID

/** Dedicated IDs are opaque strings. A partial reply keeps the entire batch queued. */
@Keep
class DedicatedRowReceipt(val acceptedIds: List<String>, val settingsVersion: Int) : QueueReceipt {
    internal fun validate(submitted: List<String>, revision: Int) {
        require(settingsVersion > 0 && settingsVersion == revision)
        val ids = submitted.toSet()
        require(ids.size == submitted.size && acceptedIds.size == ids.size && acceptedIds.toSet() == ids)
    }
}
internal class DedicatedUploadSource<T : Any, D : Any>(
    val table: UploadQueueTable,
    val elementType: Type,
    val getOldest: (Int) -> List<T>,
    val getByIds: (List<String>) -> List<T>,
    val idOf: (T) -> String,
    val toDto: (T) -> D,
    val deleteByIds: (List<String>) -> Unit,
    val plainUpload: (UUID, UploadServerEntity, Map<String, String>, CollectedUploadBody<D>) -> DedicatedRowReceipt,
)

/** Drains a dedicated stream through [QueueUpload]; a module this distribution does not support uploads nothing. */
internal class DedicatedUploadBatch<T : Any, D : Any>(
    private val context: Context,
    private val db: ChronicleDb,
    private val server: UploadServerEntity,
    private val source: DedicatedUploadSource<T, D>,
    private val rowType: Class<T>,
    private val stopped: () -> Boolean = { false },
) {
    /** @return 1 when the stream failed and its rows stay queued, otherwise 0. */
    fun execute(onFailure: ((Exception) -> Unit)? = null): Int {
        if (!DistributionUploadPolicy.allows(source.table)) return 0
        val removeFinished = deleteFinishedRows(source.idOf, source.deleteByIds)
        val upload = QueueUpload(context, db, server, rowType, object : QueueStream<T, D> {
            override val table = source.table
            override val elementType = source.elementType
            override fun next(limit: Int) = source.getOldest(limit)
            override fun retryPage(ids: List<String>) = db.retryRows(table, ids, source.getByIds, source.idOf)
            override fun rowId(item: T) = source.idOf(item)
            override fun toWire(item: T) = source.toDto(item)
            override fun post(headers: Map<String, String>, body: CollectedUploadBody<D>) =
                source.plainUpload(UUID.fromString(server.studyId), server, headers + (ChronicleHeaders.ROW_RECEIPT_HEADER to "1"), body)
            override fun remove(done: List<T>, accepted: List<T>) = removeFinished(done)
            override fun delivered(items: List<T>) = recordDelivered(db, server, source.table, items.size)
        })
        return if (onFailure == null) upload.execute(stopped) else upload.execute(stopped, onFailure = onFailure)
    }
}
