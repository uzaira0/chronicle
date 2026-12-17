package com.openlattice.chronicle.collection.directboot

import android.content.Context
import android.util.Log
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UploadServerEntity
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.Types
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.ProviderException
import java.util.UUID
import java.util.WeakHashMap

private const val TAG = "DirectBootSampleBuffer"

/**
 * Pre-unlock sensor samples for one enrollment: one append-only file in device-protected
 * storage, each record `[length][AES-GCM blob]` of a JSON sample batch. After unlock the drain
 * worker replays it through the consent gate and deletes it; erasure or withdrawal deletes it.
 */
class DirectBootSampleBuffer(private val file: File, private val cipher: DirectBootRecordCipher) {
    // Flushes already in flight must never recreate a retired file. Each writer owns its token
    // strongly but the registry does not keep abandoned buffers alive.
    private val token = Any().also { synchronized(DIRECT_BOOT_BUFFER_LOCK) { writers[it] = file.name } }

    constructor(context: Context, owner: String) :
        this(File(directBootBufferDir(context), "buffer-$owner.bin"), KeystoreDirectBootRecordCipher())

    /** Samples dropped at capacity before unlock; the diagnostics store is unreadable until then. */
    private val droppedFile = File(file.parentFile, "${file.name}.dropped")

    fun isEmpty(): Boolean = file.length() == 0L

    /** Encrypts and appends one record. A full buffer drops the batch and reports `items = 0`. */
    fun append(samples: List<SensorSampleEntry>): ModuleResult = synchronized(DIRECT_BOOT_BUFFER_LOCK) {
        if (samples.isEmpty() || token !in writers) return ModuleResult.Ok(items = 0)
        try {
            val blob = cipher.encrypt(ADAPTER.toJson(samples).toByteArray(Charsets.UTF_8))
            if (blob.size > MAX_RECORD_BYTES || file.length() + Int.SIZE_BYTES + blob.size > MAX_BUFFER_BYTES) {
                Log.e(TAG, "Direct-boot buffer full; dropping ${samples.size} sample(s)")
                runCatching { droppedFile.writeText((droppedCount() + samples.size).toString()) }
                    .onFailure { Log.e(TAG, "Unable to count dropped direct-boot samples", it) }
                return ModuleResult.Ok(items = 0)
            }
            val dir = checkNotNull(file.parentFile)
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create the direct-boot buffer directory")
            FileOutputStream(file, true).use { out ->
                DataOutputStream(out).apply { writeInt(blob.size); write(blob); flush() }
                out.fd.sync()
            }
            ModuleResult.Ok(items = samples.size)
        } catch (error: IOException) {
            appendFailed(error)
        } catch (error: GeneralSecurityException) {
            appendFailed(error)
        } catch (error: ProviderException) {
            appendFailed(error)
        }
    }

    private fun appendFailed(error: Exception): ModuleResult {
        Log.e(TAG, "Direct-boot buffer append failed", error)
        return ModuleResult.Failed(error, redactedMessage = "direct-boot buffer append failed: ${error.javaClass.simpleName}")
    }

    /**
     * Hands each record to [persist] in order, then deletes the file. When [persist] returns
     * false the file is kept for a later retry; re-persisting is safe because sample IDs are
     * insert-ignored. An unreadable record, including a torn final write, keeps every byte: the
     * file moves to `corrupt-<uuid>.bin`, which no drain opens and
     * withdrawal deletes with the directory. Samples dropped at capacity and a set-aside file are
     * handed to [reportLoss] so the study sees them in the upload diagnostics.
     */
    fun drain(
        reportLoss: (LocalOperationalIssue, Int) -> Unit,
        persist: (List<SensorSampleEntry>) -> Boolean,
    ): Boolean = synchronized(DIRECT_BOOT_BUFFER_LOCK) {
        droppedCount().takeIf { it > 0 }?.let { reportLoss(LocalOperationalIssue.DIRECT_BOOT_CAPACITY_DROPPED, it) }
        droppedFile.delete()
        if (!file.exists()) return true
        try {
            DataInputStream(file.inputStream().buffered()).use { input ->
                while (true) {
                    val batch = readRecord(input) ?: break
                    if (!persist(batch)) return false
                }
            }
        } catch (error: IOException) {
            return quarantine(error, reportLoss)
        } catch (error: GeneralSecurityException) {
            return quarantine(error, reportLoss)
        } catch (error: JsonDataException) {
            return quarantine(error, reportLoss)
        }
        file.delete() || !file.exists()
    }

    /** The stop holds the buffer lock. A torn suffix cannot supply a count, but its bytes still retire. */
    internal fun visitReadable(batch: (List<SensorSampleEntry>) -> Unit): Boolean {
        DataInputStream(file.inputStream().buffered()).use { input ->
            while (true) {
                val samples = try { readRecord(input) } catch (_: Exception) { return false }
                batch(samples ?: break)
            }
        }
        return true
    }

    /** The next record, or null only at a record boundary. */
    private fun readRecord(input: DataInputStream): List<SensorSampleEntry>? {
        input.mark(1)
        if (input.read() == -1) return null
        input.reset()
        val size = input.readInt()
        if (size !in 1..MAX_RECORD_BYTES) throw IOException("Corrupt direct-boot record length")
        val blob = ByteArray(size).also(input::readFully)
        return ADAPTER.fromJson(cipher.decrypt(blob).toString(Charsets.UTF_8)) ?: throw IOException("Empty direct-boot record")
    }

    private fun quarantine(error: Exception, reportLoss: (LocalOperationalIssue, Int) -> Unit): Boolean {
        Log.e(TAG, "Unreadable direct-boot record; keeping the buffer aside", error)
        if (!file.renameTo(File(file.parentFile, "corrupt-${UUID.randomUUID()}.bin"))) return false
        reportLoss(LocalOperationalIssue.DIRECT_BOOT_CORRUPT_RECORD, 1)
        return true
    }

    private fun droppedCount(): Int =
        runCatching { droppedFile.takeIf(File::exists)?.readText()?.trim()?.toInt() }.getOrNull() ?: 0

    companion object {
        // Access only under DIRECT_BOOT_BUFFER_LOCK. A later snapshot creates fresh writers.
        private val writers = WeakHashMap<Any, String>()

        internal fun retireWriters(owner: String? = null) {
            if (owner == null) writers.clear()
            else writers.values.removeAll { it == "buffer-$owner.bin" }
        }

        /** Encrypted pre-unlock bytes kept per enrollment; later samples are dropped. */
        const val MAX_BUFFER_BYTES: Int = 96 * 1024 * 1024

        // Keep the old per-record allocation bound when draining a larger file.
        private const val MAX_RECORD_BYTES: Int = 8 * 1024 * 1024 - Int.SIZE_BYTES

        private val ADAPTER = ChronicleJson.moshi.adapter<List<SensorSampleEntry>>(
            Types.newParameterizedType(List::class.java, SensorSampleEntry::class.java))

        /** Opaque enrollment key, so a buffer never drains into a later enrollment. */
        fun ownerKey(server: UploadServerEntity): String = MessageDigest.getInstance("SHA-256")
            .digest("${server.studyId}:${server.participantId}:${server.sourceRandomDeviceId}:${server.id}:${server.createdAt}"
                .toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(32)
    }
}
