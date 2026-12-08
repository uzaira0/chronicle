package com.openlattice.chronicle.collection.directboot

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.Build
import android.security.keystore.KeyInfo
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LocalStoreRecoveryReason
import com.openlattice.chronicle.storage.LocalStoreRecoveryRequiredException
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UploadServerEntity
import java.io.File
import java.io.RandomAccessFile
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StorageEncryptionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val sample = SensorSampleEntry(
        "e11-test-sample-canary", "accelerometer", "2026-12-06T12:00:00Z", "UTC", 1.25f, 2.5f, 5.0f, null, 3,
    )

    @Test fun sqlCipherStoreIsReadableOnlyWithTheAppKey() {
        val databaseName = "edge-encryption-${UUID.randomUUID()}.db"
        val database = context.getDatabasePath(databaseName)
        val server = UploadServerEntity(
            name = "Storage fixture",
            url = "https://edge-storage-fixture.invalid",
            studyId = UUID.randomUUID().toString(),
            participantId = "edge-participant-canary",
            sourceRandomDeviceId = UUID.randomUUID().toString(),
            apiKey = "edge-fixture-value-with-no-authority",
        )
        try {
            val store = ChronicleDb.openEncryptedDatabase(context, databaseName)
            try {
                assertTrue(store.uploadServerDao().insert(server) > 0)
                store.sensorSampleDao().insertAll(listOf(sample))
                assertEquals(listOf(sample), store.sensorSampleDao().getByIds(listOf(sample.id)))
            } finally {
                store.close()
            }
            assertTrue(database.length() > 0)
            val raw = database.readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(listOfNotNull(sample.id, server.url, server.studyId, server.participantId, server.apiKey)
                .any(raw::contains))
            if (InstrumentationRegistry.getArguments().getString("exportStorageFixture") == "true") {
                database.copyTo(context.cacheDir.resolve("edge-encryption-fixture.db"))
            }
            assertThrows(SQLiteException::class.java) {
                SQLiteDatabase.openDatabase(database.path, null, SQLiteDatabase.OPEN_READONLY).use {
                    it.rawQuery("SELECT count(*) FROM sqlite_master", null).use { cursor -> cursor.moveToFirst() }
                }
            }
            assertNonExportableKey("chronicle_db_key")
        } finally {
            context.deleteDatabase(databaseName)
        }
    }

    @Test fun directBootKeepsEarlierSamplesAndReportsATruncatedRecord() {
        val directory = context.createDeviceProtectedStorageContext().cacheDir
            .resolve("edge-direct-boot-${UUID.randomUUID()}")
        try {
            val file = File(directory, "samples.bin")
            val buffer = DirectBootSampleBuffer(file, KeystoreDirectBootRecordCipher())
            assertEquals(ModuleResult.Ok(1), buffer.append(listOf(sample)))
            assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains(sample.id))
            file.appendBytes(byteArrayOf(0, 0, 0, 64, 1, 2, 3))
            val bytes = file.readBytes()
            val issues = mutableListOf<Pair<LocalOperationalIssue, Int>>()
            val recovered = mutableListOf<SensorSampleEntry>()
            assertTrue(buffer.drain({ issue, count -> issues.add(issue to count) }) { batch ->
                recovered.addAll(batch)
                true
            })
            assertEquals(listOf(sample), recovered)
            assertEquals(listOf(LocalOperationalIssue.DIRECT_BOOT_CORRUPT_RECORD to 1), issues)
            assertArrayEquals(bytes, directory.listFiles()!!.single().readBytes())
            assertNonExportableKey("chronicle_direct_boot_buffer")
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun damagedDatabasePageRequiresRecoveryAndPreservesTheFile() {
        val name = "edge-corrupt-${UUID.randomUUID()}.db"
        val file = context.getDatabasePath(name)
        try {
            withStore(name) { store ->
                store.sensorSampleDao().insertAll(listOf(sample))
            }
            flipByte(file, 128)
            val corrupted = file.readBytes()
            val failure = assertThrows(LocalStoreRecoveryRequiredException::class.java) {
                ChronicleDb.openEncryptedDatabase(context, name).close()
            }
            assertEquals(LocalStoreRecoveryReason.DATABASE_OPEN_FAILED, failure.recoveryReason)
            assertArrayEquals(corrupted, file.readBytes())
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun damagedWalCannotApplyItsChangedFrame() {
        val original = "edge-wal-${UUID.randomUUID()}.db"
        val clone = "edge-wal-${UUID.randomUUID()}.db"
        val database = context.getDatabasePath(original)
        val wal = File("${database.path}-wal")
        val replica = context.getDatabasePath(clone)
        val replicaWal = File("${replica.path}-wal")
        try {
            withStore(original) { store ->
                store.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals("checkpoint was busy", 0, cursor.getInt(0))
                }
                store.sensorSampleDao().insertAll(listOf(sample))
                database.copyTo(replica)
                wal.copyTo(replicaWal)
                withStore(clone) {
                    assertEquals(listOf(sample), it.sensorSampleDao().getByIds(listOf(sample.id)))
                }
                assertTrue(context.deleteDatabase(clone))
                database.copyTo(replica)
                wal.copyTo(replicaWal)
                // Change a byte in the final encrypted page frame, keeping its SQLite frame checksum unchanged.
                flipByte(replicaWal, replicaWal.length() - 128)
                try {
                    withStore(clone) {
                        assertTrue(it.sensorSampleDao().getByIds(listOf(sample.id)).isEmpty())
                    }
                } catch (failure: LocalStoreRecoveryRequiredException) {
                    assertEquals(LocalStoreRecoveryReason.DATABASE_OPEN_FAILED, failure.recoveryReason)
                }
            }
        } finally {
            context.deleteDatabase(clone)
            context.deleteDatabase(original)
        }
    }

    @Test fun directBootRejectsARecordWithChangedCiphertext() {
        val directory = context.createDeviceProtectedStorageContext().cacheDir.resolve("edge-flip-${UUID.randomUUID()}")
        try {
            val file = directory.resolve("samples.bin")
            val cipher = KeystoreDirectBootRecordCipher()
            val buffer = DirectBootSampleBuffer(file, cipher)
            assertEquals(ModuleResult.Ok(1), buffer.append(listOf(sample)))
            flipByte(file, file.length() - 1)
            val corrupted = file.readBytes()
            assertThrows(GeneralSecurityException::class.java) { cipher.decrypt(corrupted.copyOfRange(4, corrupted.size)) }
            val issues = mutableListOf<Pair<LocalOperationalIssue, Int>>()
            assertTrue(buffer.drain({ issue, count -> issues.add(issue to count) }) { error("Unreadable sample reached the sink") })
            assertEquals(listOf(LocalOperationalIssue.DIRECT_BOOT_CORRUPT_RECORD to 1), issues)
            assertArrayEquals(corrupted, directory.listFiles()!!.single().readBytes())
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun withStore(name: String, block: (ChronicleDb) -> Unit) {
        val store = ChronicleDb.openEncryptedDatabase(context, name)
        try {
            block(store)
        } finally {
            store.close()
        }
    }

    private fun flipByte(file: File, offset: Long) {
        RandomAccessFile(file, "rw").use {
            it.seek(offset)
            val original = it.readUnsignedByte()
            it.seek(offset)
            it.writeByte(original xor 1)
        }
    }

    private fun assertNonExportableKey(alias: String) {
        val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null) as SecretKey
        val details = SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore").getKeySpec(key, KeyInfo::class.java) as KeyInfo
        assertNull(key.format)
        assertNull(key.encoded)
        assertEquals(256, details.keySize)
        assertEquals(listOf("GCM"), details.blockModes.toList())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Log.i("StorageEncryptionTest", "$alias security level=${details.securityLevel}; keySize=${details.keySize}")
        }
    }
}
