package com.openlattice.chronicle.collection.directboot

import android.content.Context
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.preferences.DirectBootSensorSnapshot
import com.openlattice.chronicle.preferences.clearDirectBootSensorSnapshot
import com.openlattice.chronicle.storage.LifecycleStateEntity
import com.openlattice.chronicle.storage.checkLocalStoreWrite
import android.util.Base64
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest
import java.util.BitSet
import java.util.UUID

/**
 * Called under the research stop. First move this enrollment's file out of the drain path. Its
 * random file token commits with the STOP count so death before unlink cannot count it twice.
 */
internal object DirectBootStop {
    fun revokeWriters() = synchronized(DIRECT_BOOT_BUFFER_LOCK) {
        DirectBootSampleBuffer.retireWriters()
    }

    fun beginTerminalStop(context: Context) = synchronized(DIRECT_BOOT_BUFFER_LOCK) {
        revokeWriters()
        checkLocalStoreWrite(clearDirectBootSensorSnapshot(context))
    }

    private fun files(context: Context) = directBootBufferDir(context).let { dir ->
        if (!dir.exists()) emptyList() else checkNotNull(dir.listFiles()).toList()
    }

    private fun File.retired(key: String) = name.startsWith("stopped-$key-")
    private val File.marker get() = "stopped-buffer:" + name.removePrefix("stopped-")

    fun retire(context: Context, owner: UploadServerEntity) = synchronized(DIRECT_BOOT_BUFFER_LOCK) {
        val key = DirectBootSampleBuffer.ownerKey(owner)
        DirectBootSampleBuffer.retireWriters(key)
        if (DirectBootSensorSnapshot(context).owner() == key) {
            checkLocalStoreWrite(clearDirectBootSensorSnapshot(context))
        }
        val dir = directBootBufferDir(context)
        val active = File(dir, "buffer-$key.bin")
        if (active.exists()) {
            checkLocalStoreWrite(active.renameTo(File(dir, "stopped-$key-${UUID.randomUUID()}.bin")))
        }
    }

    /**
     * Files are append-only until a completed drain. The first ciphertext identifies the file
     * across retirement/rename. A bit per settled position survives partial drains and commits
     * with the count. No readings or stable sample identifiers enter this receipt.
     */
    private class Positions(val db: ChronicleDb, owner: String, file: File) {
        private val dao = db.lifecycleStateDao()
        private val marker = if (file.length() < 36) null else {
            val prefix = ByteArray(36)
            DataInputStream(file.inputStream()).use { it.readFully(prefix) }
            val digest = MessageDigest.getInstance("SHA-256").digest(prefix)
            "stopped-readings:$owner:" + Base64.encodeToString(digest, Base64.NO_WRAP)
        }
        private val bits = marker?.let { dao.get(it) }?.let {
            BitSet.valueOf(Base64.decode(it.value, Base64.NO_WRAP))
        } ?: BitSet()
        private var index = 0

        fun remaining(batch: List<SensorSampleEntry>) = batch.filterNot { bits[index++] }

        fun settle(batch: List<SensorSampleEntry>, removed: (SensorSampleEntry) -> Boolean) {
            for (sample in batch) {
                if (!bits[index] && removed(sample)) bits.set(index)
                index++
            }
        }

        fun save() {
            if (marker != null && !bits.isEmpty) dao.upsert(LifecycleStateEntity(marker,
                Base64.encodeToString(bits.toByteArray(), Base64.NO_WRAP), System.currentTimeMillis()))
        }

        fun clear() {
            if (marker != null && !bits.isEmpty) dao.delete(marker)
        }
    }

    fun settle(context: Context, db: ChronicleDb, owner: UploadServerEntity,
               removed: (SensorSampleEntry) -> Boolean) = synchronized(DIRECT_BOOT_BUFFER_LOCK) {
        val key = DirectBootSampleBuffer.ownerKey(owner)
        val file = File(directBootBufferDir(context), "buffer-$key.bin")
        if (file.exists()) {
            val positions = Positions(db, key, file)
            DirectBootSampleBuffer(file, KeystoreDirectBootRecordCipher()).visitReadable { positions.settle(it, removed) }
            positions.save()
        }
    }

    fun drain(context: Context, db: ChronicleDb, owner: UploadServerEntity,
              reportLoss: (LocalOperationalIssue, Int) -> Unit,
              persist: (List<SensorSampleEntry>) -> Boolean): Boolean = synchronized(DIRECT_BOOT_BUFFER_LOCK) {
        val key = DirectBootSampleBuffer.ownerKey(owner)
        val positions = Positions(db, key, File(directBootBufferDir(context), "buffer-$key.bin"))
        val complete = DirectBootSampleBuffer(context, key).drain(reportLoss) { persist(positions.remaining(it)) }
        if (complete) positions.clear()
        complete
    }

    fun visit(context: Context, db: ChronicleDb, owner: UploadServerEntity, terminal: Boolean,
              batch: (List<SensorSampleEntry>) -> Unit) = synchronized(DIRECT_BOOT_BUFFER_LOCK) {
        if (terminal) revokeWriters()
        val key = DirectBootSampleBuffer.ownerKey(owner)
        val dao = db.lifecycleStateDao()
        for (file in files(context)) {
            if (terminal && file.name.startsWith("corrupt-")) error("Incomplete direct-boot inventory")
            val inScope = file.retired(key) || (terminal && file.name == "buffer-$key.bin")
            if (!inScope || dao.get(file.marker) != null) continue
            val positions = Positions(db, key, file)
            val complete = DirectBootSampleBuffer(file, KeystoreDirectBootRecordCipher()).visitReadable {
                batch(positions.remaining(it))
            }
            if (terminal) check(complete) { "Incomplete direct-boot inventory" }
            else dao.upsert(LifecycleStateEntity(file.marker, "1", System.currentTimeMillis()))
        }
    }

    fun finish(context: Context, db: ChronicleDb, owner: UploadServerEntity) = synchronized(DIRECT_BOOT_BUFFER_LOCK) {
        val key = DirectBootSampleBuffer.ownerKey(owner)
        files(context).filter { it.retired(key) }.forEach { file ->
            checkLocalStoreWrite(file.delete() || !file.exists())
        }
        // Stale receipts are harmless if cleanup fails after unlink. No payload or sample IDs remain.
        runCatching {
            db.lifecycleStateDao().clearObservations("stopped-buffer:$key-", emptyList())
            db.lifecycleStateDao().clearObservations("stopped-readings:$key:", emptyList())
        }
        Unit
    }
}
