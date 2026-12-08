package com.openlattice.chronicle.collection.directboot

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.sink.SensorSampleSink
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.services.sensors.SENSOR_UPLOAD_BATCH_SIZE
import com.openlattice.chronicle.services.sensors.SensorUploadWorkerDelegate
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.LocalStoreRecoveryReason
import com.openlattice.chronicle.storage.LocalStoreRecoveryRequiredException
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UploadQueueTable
import java.io.File
import java.io.RandomAccessFile
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EnrollmentQueueDeviceTest {
    @Test fun replayAndMalformedRowInTheRealQueue() {
        val (context, db) = enrolledStore()
        val server = checkNotNull(db.uploadServerDao().getConfiguredServer())
        ResearchPersistenceGate.initialize(context)
        val module = AndroidCollectionSource.SENSOR_LIGHT
        check(ResearchPersistenceGate.collectsNow(context, module)) { "This test requires consent for light samples" }

        val capture = OffsetDateTime.now()
        val group = UUID.randomUUID().mostSignificantBits
        val rows = (1..SENSOR_UPLOAD_BATCH_SIZE + 2).map { sequence ->
            SensorSampleEntry(UUID(group, Long.MIN_VALUE or sequence.toLong()).toString(), AndroidSensorType.light.name,
                capture.plusNanos(sequence * 1_000L).toString(), ZoneId.systemDefault().id, 42.625f, null, null, null, 3,
                valuesJson = "[42.625]")
        }
        val malformed = rows.last()
        val valid = rows.dropLast(1)
        val dao = db.sensorSampleDao()
        val sink = SensorSampleSink(dao, ResearchPersistenceGate.guard(context, module))
        val worker = SensorUploadWorkerDelegate(context, db)
        Log.i("EnrollmentQueueDeviceTest", "sensor=light capture=$capture first=${valid.first().id} " +
            "last=${valid.last().id} expected=${valid.size} malformed=${malformed.id}")
        try {
            assertEquals(ModuleResult.Ok(rows.size), sink.write(rows))
            assertEquals(ModuleResult.Ok(1), sink.write(listOf(valid.first())))
            assertEquals(rows.size, dao.getByIds(rows.map { it.id }).size)
            db.openHelper.writableDatabase.execSQL("UPDATE sensor_samples SET timestamp = ? WHERE id = ?",
                arrayOf("invalid-device-clock", malformed.id))
            assertEquals("invalid-device-clock", dao.getByIds(listOf(malformed.id)).single().timestamp)
            val plaintext = listOfNotNull(
                "participant ID" to server.participantId, "study ID" to server.studyId,
                "study label" to server.name, "device identifier" to server.sourceRandomDeviceId,
                "server URL" to server.url, "sample UUID" to valid.first().id, "sensor values" to "[42.625]",
                server.apiKey?.takeIf(String::isNotBlank)?.let { "enrollment credential" to it },
            )
            verifyPrivateStorage(context.dataDir, "credential-protected", plaintext)
            verifyPrivateStorage(context.createDeviceProtectedStorageContext().dataDir, "device-protected", plaintext)
            assertEquals(0, ResearchPersistenceGate.runIfEnrolled(context) { worker.execute() })
            assertTrue(dao.getByIds(rows.map { it.id }).isEmpty())
            val quarantineId = "${UploadQueueTable.SENSOR.tableName}:${server.id}:${server.createdAt}:${malformed.id}"
            assertEquals(LocalOperationalIssue.SAMPLE_QUARANTINED.name, db.localDataQuarantineDao().byId(quarantineId)?.reason)
            assertEquals(ModuleResult.Ok(1), sink.write(listOf(valid.first())))
            assertEquals(0, ResearchPersistenceGate.runIfEnrolled(context) { worker.execute() })
            assertTrue(dao.getByIds(listOf(valid.first().id)).isEmpty())
        } finally {
            dao.deleteByIds(rows.map { it.id })
        }
    }

    @Test fun liveWalAndCheckpointIntegrity() {
        val (context, db) = enrolledStore()
        check(context.getSystemService(ConnectivityManager::class.java).activeNetwork == null) { "Run this drill offline" }
        val live = context.getDatabasePath("chronicle_encrypted")
        val liveWal = live.resolveSibling("${live.name}-wal")
        val id = UUID.randomUUID()
        val name = "edge-live-integrity-$id.db"
        val replica = context.getDatabasePath(name)
        val replicaWal = replica.resolveSibling("$name-wal")
        val sample = SensorSampleEntry(id.toString(), AndroidSensorType.light.name, OffsetDateTime.now().toString(),
            ZoneId.systemDefault().id, 45.625f, null, null, null, 3, valuesJson = "[45.625]")
        val dao = db.sensorSampleDao()
        ResearchPersistenceGate.initialize(context)
        val module = AndroidCollectionSource.SENSOR_LIGHT
        check(ResearchPersistenceGate.collectsNow(context, module)) { "This test requires consent for light samples" }
        val sink = SensorSampleSink(dao, ResearchPersistenceGate.guard(context, module))
        fun replicaHasSample(): Boolean {
            val store = ChronicleDb.openEncryptedDatabase(context, name)
            try {
                return store.sensorSampleDao().getByIds(listOf(sample.id)).isNotEmpty()
            } finally {
                store.close()
            }
        }
        try {
            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use {
                assertTrue(it.moveToFirst())
                assertEquals("checkpoint was busy", 0, it.getInt(0))
            }
            live.copyTo(replica)
            assertEquals(ModuleResult.Ok(1), sink.write(listOf(sample)))
            assertEquals(listOf(sample.id), dao.getByIds(listOf(sample.id)).map { it.id })
            val wal = liveWal.readBytes()
            assertTrue("The live WAL must contain a committed frame", wal.size > 128)
            // An authenticated earlier checkpoint is readable with the same installation's key.
            assertFalse(replicaHasSample())
            assertTrue(context.deleteDatabase(name))
            live.copyTo(replica)
            replicaWal.writeBytes(wal)
            assertTrue(replicaHasSample())
            assertTrue(context.deleteDatabase(name))
            live.copyTo(replica)
            replicaWal.writeBytes(wal)
            RandomAccessFile(replicaWal, "rw").use {
                val offset = wal.size - 128L
                it.seek(offset)
                val byte = it.readUnsignedByte()
                it.seek(offset)
                it.writeByte(byte xor 1)
            }
            try {
                assertFalse(replicaHasSample())
            } catch (failure: LocalStoreRecoveryRequiredException) {
                assertEquals(LocalStoreRecoveryReason.DATABASE_OPEN_FAILED, failure.recoveryReason)
            }
            Log.i("EnrollmentQueueDeviceTest", "live-wal-bytes=${wal.size} changed-frame-rejected sample=$id " +
                "older-authenticated-checkpoint-accepted")
        } finally {
            dao.deleteByIds(listOf(sample.id))
            context.deleteDatabase(name)
        }
    }

    private fun enrolledStore(): Pair<Context, ChronicleDb> {
        val arguments = InstrumentationRegistry.getArguments()
        val expectedParticipant = arguments.getString("edgeParticipant")
        assumeTrue("Requires explicit test enrollment", expectedParticipant?.startsWith("tablet-debug-") == true)
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(context.packageName == "com.bcm.chronicle.debug")
        val db = ChronicleDb.getInstance(context)
        val server = checkNotNull(db.uploadServerDao().getConfiguredServer())
        check(server.participantId == expectedParticipant && server.studyId == arguments.getString("edgeStudy"))
        return context to db
    }

    private fun verifyPrivateStorage(directory: File, storage: String, values: List<Pair<String, String>>) {
        val root = directory.canonicalFile
        val files = root.walkTopDown().onEnter { it == it.canonicalFile }.filter { it.isFile && it == it.canonicalFile }
        val matches = linkedSetOf<String>()
        val encoded = values.filter { it.second.isNotEmpty() }.map { (label, value) ->
            label to value.toByteArray(Charsets.UTF_8).toString(Charsets.ISO_8859_1)
        }
        for (file in files) {
            if (file.length() == 0L) continue
            val relativePath = values.fold(file.relativeTo(root).path) { path, (_, value) ->
                if (value.isEmpty()) path else path.replace(value, "<redacted>")
            }
            matchingLabelsInFile(file, encoded).forEach { label ->
                matches.add("$storage/$relativePath contains $label")
            }
        }
        assertTrue(matches.joinToString("\n"), matches.isEmpty())
    }

    private fun matchingLabelsInFile(file: File, encoded: List<Pair<String, String>>): Set<String> = file.inputStream().use { stream ->
        val matches = linkedSetOf<String>()
        val buffer = ByteArray(65_536)
        var tail = ""
        val overlap = encoded.maxOf { it.second.length } - 1
        while (true) {
            val count = stream.read(buffer)
            if (count == -1) break
            val text = tail + String(buffer, 0, count, Charsets.ISO_8859_1)
            encoded.filter { (_, value) -> text.contains(value) }.mapTo(matches) { (label, _) -> label }
            tail = text.takeLast(overlap)
        }
        matches
    }
}
