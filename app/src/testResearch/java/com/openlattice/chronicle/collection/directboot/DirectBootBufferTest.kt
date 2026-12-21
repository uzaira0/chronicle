package com.openlattice.chronicle.collection.directboot

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.UserManager
import android.os.SystemClock
import android.provider.Settings
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.data.CaptureWindow
import com.openlattice.chronicle.data.HardStop
import com.openlattice.chronicle.data.ParticipationStatus
import com.openlattice.chronicle.time.ServerClock
import com.openlattice.chronicle.android.AndroidSensorSetting
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.core.ModuleResult
import com.openlattice.chronicle.collection.state.ParticipantDecision
import com.openlattice.chronicle.collection.state.SettingsApplicationOutcome
import com.openlattice.chronicle.collection.state.ResearchErasureTestFixture
import com.openlattice.chronicle.collection.state.StorageAdmission
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.collection.state.stopCounts
import com.openlattice.chronicle.collection.state.stopOnPersistenceWorker
import com.openlattice.chronicle.services.upload.backupDestination
import com.openlattice.chronicle.services.upload.holdUnknownDecision
import com.openlattice.chronicle.services.upload.recordDeletions
import com.openlattice.chronicle.storage.CollectionModuleStateEntity
import com.openlattice.chronicle.preferences.DirectBootSensorSnapshot
import com.openlattice.chronicle.preferences.SensorSettings
import com.openlattice.chronicle.receivers.lifecycle.LockedBootReceiver
import com.openlattice.chronicle.services.sensors.HardwareSensorService
import com.openlattice.chronicle.services.upload.LocalOperationalIssue
import com.openlattice.chronicle.services.upload.LocalUploadDiagnosticsStore
import com.openlattice.chronicle.services.upload.LocalUploadModuleFamily
import com.openlattice.chronicle.storage.SensorSampleEntry
import java.io.File
import java.io.RandomAccessFile
import java.security.KeyStoreException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import com.openlattice.chronicle.collection.settings.androidSettings

/** Locked-boot collection: snapshot-gated start, one encrypted file, consent-gated drain at unlock. */
abstract class DirectBootBufferFixture : ResearchErasureTestFixture() {
    protected val module = AndroidCollectionSource.SENSOR_ACCELEROMETER

    protected fun sample(id: String, type: AndroidSensorType = AndroidSensorType.accelerometer) = SensorSampleEntry(id, type.name,
        "2026-07-15T18:18:09.282Z", "UTC", 0.1f, -9.8f, 0.02f, null, 3)

    protected fun quarantined(): List<File> = directBootBufferDir(context).listFiles().orEmpty()
        .filter { it.name.startsWith("corrupt-") }

    /** Unlocked refresh, then a locked runtime write through the service's direct-boot sink. */
    protected fun collectWhileLocked(vararg ids: String): File {
        SensorSettings(context).applyResolvedSensors(mapOf(AndroidSensorType.accelerometer to
            AndroidSensorSetting(sensors = setOf(AndroidSensorType.accelerometer))))
        DirectBootSnapshotWriter.refresh(context)
        val owner = DirectBootSensorSnapshot(context).owner()!!
        val sink = HardwareSensorService.directBootSink(DirectBootSampleBuffer(context, owner))
        ids.forEach { assertEquals(ModuleResult.Ok(1), sink.write(listOf(sample(it)))) }
        return File(directBootBufferDir(context), "buffer-$owner.bin").also { assertTrue(it.length() > 0) }
    }

    protected fun lockedBootStarts(): Int {
        shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(false)
        var starts = 0
        val counting = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun startForegroundService(intent: Intent): ComponentName? { starts++; return intent.component }
        }
        try {
            LockedBootReceiver().onReceive(counting, Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED))
        } finally {
            shadowOf(context.getSystemService(UserManager::class.java)).setUserUnlocked(true)
        }
        return starts
    }
}

class DirectBootRetirementTest : DirectBootBufferFixture() {
    private fun declineRequiredUsage() {
        val usage = AndroidCollectionSource.USAGE_EVENTS
        stopOnPersistenceWorker {
            db.collectionModuleStateDao().upsert(CollectionModuleStateEntity(
                usage.id, true, ParticipantDecision.ACCEPTED.name, 0, true, 1))
        }
        decide(usage, false)
    }

    private fun stoppedSamples() = db.openHelper.readableDatabase.query(
        "SELECT COALESCE(sum(value),0) FROM lifecycle_state WHERE key GLOB ?",
        arrayOf("deleted:${owner.backupDestination}:*:${module.id}:STOP")).use {
        check(it.moveToFirst())
        it.getInt(0)
    }

    private fun terminalCount() = db.runInTransaction<Map<String, Int>> {
        db.stopCounts(owner, terminal = true, context = context)
    }

    @Test fun terminalInventoryAndDirectoryErasureBothRevokeOutstandingWriters() {
        val file = collectWhileLocked("a")
        val key = DirectBootSampleBuffer.ownerKey(owner)
        val stale = DirectBootSampleBuffer(context, key)
        DirectBootStop.beginTerminalStop(context)
        assertEquals(0, lockedBootStarts())
        assertEquals(ModuleResult.Ok(0), stale.append(listOf(sample("before-count"))))
        val beforeCount = DirectBootSampleBuffer(context, key)
        assertEquals(mapOf(module.id to 1), terminalCount())
        assertEquals(ModuleResult.Ok(0), beforeCount.append(listOf(sample("after-count"))))
        val beforeClear = DirectBootSampleBuffer(context, key)
        assertTrue(clearDirectBootSensorBuffer(context))
        assertEquals(ModuleResult.Ok(0), beforeClear.append(listOf(sample("after-clear"))))
        assertFalse(file.exists())
        val missing = DirectBootSampleBuffer(file, KeystoreDirectBootRecordCipher())
        assertTrue(clearDirectBootSensorBuffer(context))
        assertEquals(ModuleResult.Ok(0), missing.append(listOf(sample("no-owner"))))
        assertFalse(file.exists())
    }

    @Test fun delayedDrainAfterClosedStopCountsOnlyDefiniteOldReadingsOnceAcrossPartialDrains() {
        Settings.Global.putInt(context.contentResolver, Settings.Global.BOOT_COUNT, 1)
        val now = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        ServerClock.of(context).measure(utc(now).toInstant(), elapsed, elapsed)
        val start = utc(now - 50_000)
        val window = CaptureWindow(start, utc(now - 30_000))
        val partial = sample("partial").copy(timestamp = utc(now - 60_000).toString())
        val old = partial.copy(id = "old")
        val after = sample("after").copy(timestamp = utc(now - 10_000).toString())
        val buffer = DirectBootSampleBuffer(context, DirectBootSampleBuffer.ownerKey(owner))
        assertEquals(ModuleResult.Ok(3), buffer.append(listOf(partial, old, after)))
        db.sensorSampleDao().insertAll(listOf(partial))
        repeat(2) {
            assertTrue(onPersistenceWorker {
                ResearchPersistenceGate.applyParticipationStatus(context, owner, fence.settingsGeneration(),
                    ParticipationStatus.ENROLLED, listOf(window), HardStop(1, start))
            })
            assertEquals(2, stoppedSamples())
        }
        assertEquals(mapOf(module.id to 1), terminalCount())
        assertFalse(DirectBootStop.drain(context, db, owner, { _, _ -> }) { false })
        assertTrue(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertEquals(listOf("after"), db.sensorSampleDao().getOldest(10).map { it.id })
        assertEquals(2, stoppedSamples())
    }

    @Test fun delayedDrainCannotRestoreReadingsAfterARequiredSiblingDecline() {
        val file = collectWhileLocked("a")
        val stale = DirectBootSampleBuffer(context, DirectBootSampleBuffer.ownerKey(owner))
        assertTrue(file.exists())
        declineRequiredUsage()
        assertFalse(file.exists())
        assertEquals(0, lockedBootStarts())
        assertEquals(ModuleResult.Ok(0), stale.append(listOf(sample("late"))))
        decide(AndroidCollectionSource.USAGE_EVENTS, true)
        assertTrue(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertEquals(0, db.sensorSampleDao().count())
        assertEquals(1, stoppedSamples())
    }

    @Test fun interruptedDrainDeduplicatesBufferedAndRoomCopiesAndKeepsMissingConsentEvidence() {
        val file = collectWhileLocked("held", "buffered", "buffered")
        db.sensorSampleDao().insertAll(listOf(sample("held")))
        db.holdUnknownDecision(owner, 1, 1)
        assertEquals(mapOf(module.id to 2), terminalCount())
        declineRequiredUsage()
        assertFalse(file.exists())
        assertEquals(1, stoppedSamples())
        assertEquals(listOf("held"), db.sensorSampleDao().getByIds(listOf("held")).map { it.id })
    }

    @Test fun deathAfterRetirementBeforeCountingLeavesNoDrainableFileAndRetryCountsIt() {
        val file = collectWhileLocked("a")
        DirectBootStop.retire(context, owner)
        assertFalse(file.exists())
        assertTrue(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertEquals(0, db.sensorSampleDao().count())
        declineRequiredUsage()
        assertEquals(1, stoppedSamples())
        assertTrue(terminalCount().isEmpty())
    }

    @Test fun deathAfterCountBeforeUnlinkDoesNotCountTwiceOrAffectAnotherOwner() {
        collectWhileLocked("a")
        val other = DirectBootSampleBuffer(context, DirectBootSampleBuffer.ownerKey(owner.copy(id = owner.id + 1)))
        assertEquals(ModuleResult.Ok(1), other.append(listOf(sample("b"))))
        DirectBootStop.retire(context, owner)
        db.runInTransaction {
            val counts = db.stopCounts(owner, context = context)
            db.recordDeletions(owner, counts.mapKeys { (source, _) -> source to "STOP" })
        }
        assertEquals(1, stoppedSamples())
        declineRequiredUsage()
        assertEquals(1, stoppedSamples())
        assertFalse(other.isEmpty())
        assertTrue(directBootBufferDir(context).listFiles().orEmpty().none { it.name.startsWith("stopped-") })
    }

    @Test fun unreadableSuffixMakesTerminalInventoryUnavailableButCannotPreventErasure() {
        val file = collectWhileLocked("a")
        file.appendBytes(byteArrayOf(0, 0, 0, 64, 1, 2, 3))
        assertTrue(runCatching { terminalCount() }.isFailure)
        declineRequiredUsage()
        assertEquals(1, stoppedSamples())
        assertFalse(file.exists())
        assertTrue(directBootBufferDir(context).listFiles().orEmpty().none { it.name.startsWith("stopped-") })
    }
}

class DirectBootBufferTest : DirectBootBufferFixture() {
    @Test fun lockedBootThenUnlockQueuesTheBufferedRows() {
        val file = collectWhileLocked("a", "b")
        assertEquals(1, lockedBootStarts())
        assertTrue(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertEquals(2, db.sensorSampleDao().count())
        assertFalse("a drained buffer is deleted", file.exists())
    }

    @Test fun configuredSensorsKeepTheStudyRequestedSetBeforeHardwareFiltering() {
        val requested = androidSettings(sources = mapOf(
            module to AndroidSourceSetting(enabled = true),
            AndroidCollectionSource.SENSOR_GYROSCOPE to
                AndroidSourceSetting(enabled = true)))
        assertEquals(SettingsApplicationOutcome.APPLIED, onPersistenceWorker {
            coordinator.applyFetchedSettings(owner, fence.settingsGeneration(), requested)
        })
        assertEquals(setOf(AndroidSensorType.accelerometer, AndroidSensorType.gyroscope),
            SensorSettings(context).getConfiguredSensors())
    }

    @Test fun disabledSensorKeepsPendingSamplesUntilCollectionResumes() {
        val file = collectWhileLocked("held")
        consent(module, ParticipantDecision.ACCEPTED, enabled = false)
        assertFalse(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertTrue(file.exists())
        assertEquals(0, db.sensorSampleDao().count())
        consent(module, ParticipantDecision.ACCEPTED)
        assertTrue(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertEquals(listOf("held"), db.sensorSampleDao().getOldest(10).map { it.id })
    }

    @Test fun anUnknownSensorIsRetainedUntilItsDispositionCanBeDetermined() {
        val file = collectWhileLocked("known")
        DirectBootSampleBuffer(file, KeystoreDirectBootRecordCipher()).append(
            listOf(sample("future").copy(sensorType = "future_sensor")))
        assertFalse(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertTrue(file.exists())
    }

    @Test fun sensorErasureDeletesUnreadableArchivesContainingItsSamples() {
        val file = collectWhileLocked("private")
        file.appendBytes(byteArrayOf(0, 0, 0, 3, 1, 2, 3))
        assertTrue(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertEquals(1, quarantined().size)
        decide(module, false)
        assertTrue(quarantined().isEmpty())
        assertEquals(0, db.sensorSampleDao().count())
    }

    @Test fun noSnapshotOrWithdrawnConsentCollectsNothing() {
        assertEquals("no snapshot, no locked-boot start", 0, lockedBootStarts())
        val file = collectWhileLocked("a")
        consent(module, ParticipantDecision.DECLINED)
        DirectBootSnapshotWriter.refresh(context)
        assertEquals("withdrawn consent, no locked-boot start", 0, lockedBootStarts())
        assertTrue(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertEquals("the drain refuses samples of a withdrawn sensor", 0, db.sensorSampleDao().count())
        assertFalse(file.exists())
    }

    @Test fun sensorErasureKeepsOtherSensorsAndWithdrawalDeletesTheFile() {
        val file = collectWhileLocked("a")
        assertEquals(ModuleResult.Ok(1), DirectBootSampleBuffer(file, KeystoreDirectBootRecordCipher())
            .append(listOf(sample("g", AndroidSensorType.gyroscope))))
        eraseAndReaccept(module)
        assertTrue("erasing one sensor keeps the other sensors' pre-unlock samples", file.exists())
        assertTrue(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertEquals("re-consent does not restore the erased sensor's samples", listOf("g"),
            db.sensorSampleDao().getOldest(10).map { it.id })
        val withdrawn = collectWhileLocked("b")
        assertTrue(clearDirectBootSensorBuffer(context))
        assertFalse("withdrawal and recovery erase every pre-unlock file", withdrawn.exists())
    }

    @Test fun truncatedTailIsReportedAfterDrainingEarlierRecords() {
        val file = collectWhileLocked("a", "b")
        file.appendBytes(byteArrayOf(0, 0, 0, 64, 1, 2, 3))
        val bytes = file.readBytes()
        assertTrue(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertEquals(2, db.sensorSampleDao().count())
        assertFalse(file.exists())
        assertArrayEquals(bytes, quarantined().single().readBytes())
        assertEquals(1, onPersistenceWorker { LocalUploadDiagnosticsStore.of(context).recent() }
            .single { it.issue == LocalOperationalIssue.DIRECT_BOOT_CORRUPT_RECORD.name }.count)
    }

    @Test fun unreadableMiddleRecordKeepsEveryByte() {
        val file = collectWhileLocked("a")
        file.appendBytes(byteArrayOf(0, 0, 0, 3, 1, 2, 3))
        collectWhileLocked("b")
        val bytes = file.readBytes()
        assertTrue(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertEquals(1, db.sensorSampleDao().count())
        assertArrayEquals("the unreadable record and every record after it are kept", bytes, quarantined().single().readBytes())
        assertFalse("the next locked boot starts a fresh buffer", file.exists())
    }

    @Test fun capacityDropsAndSetAsideRecordsReachTheUploadDiagnostics() {
        val file = collectWhileLocked("a")
        RandomAccessFile(file, "rw").use { it.setLength(96L * 1024 * 1024) }
        val buffer = DirectBootSampleBuffer(file, KeystoreDirectBootRecordCipher())
        assertEquals(ModuleResult.Ok(0), buffer.append(listOf(sample("b"), sample("c"))))
        assertEquals(ModuleResult.Ok(0), buffer.append(listOf(sample("d"))))
        assertTrue(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertEquals("records before the unreadable one still drain", 1, db.sensorSampleDao().count())
        val issues = onPersistenceWorker { LocalUploadDiagnosticsStore.of(context).recent() }
            .filter { it.moduleFamily == LocalUploadModuleFamily.SENSOR.name }
            .associate { it.issue to it.count }
        assertEquals(mapOf(LocalOperationalIssue.DIRECT_BOOT_CAPACITY_DROPPED.name to 3,
            LocalOperationalIssue.DIRECT_BOOT_CORRUPT_RECORD.name to 1), issues)
        assertTrue(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertEquals("a reported loss is reported once", 1, onPersistenceWorker {
            LocalUploadDiagnosticsStore.of(context).recent()
        }.single { it.issue == LocalOperationalIssue.DIRECT_BOOT_CORRUPT_RECORD.name }.count)
    }

    @Test fun bufferStillAcceptsSamplesAtTheFormerEightMebibyteLimit() {
        val file = collectWhileLocked("a")
        val formerLimit = 8L * 1024 * 1024
        RandomAccessFile(file, "rw").use { it.setLength(formerLimit) }
        val buffer = DirectBootSampleBuffer(file, KeystoreDirectBootRecordCipher())
        assertEquals(ModuleResult.Ok(1), buffer.append(listOf(sample("b"))))
        assertTrue(file.length() > formerLimit)
        assertEquals(96 * 1024 * 1024, DirectBootSampleBuffer.MAX_BUFFER_BYTES)
    }

    @Test fun largerBufferStillRejectsAnOversizedRecordBeforeDecryption() {
        val file = collectWhileLocked("a")
        RandomAccessFile(file, "rw").use {
            val oversized = 8 * 1024 * 1024
            it.writeInt(oversized)
            it.setLength(oversized.toLong() + Int.SIZE_BYTES)
        }
        val cipher = object : DirectBootRecordCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray = error("No append expected")
            override fun decrypt(blob: ByteArray): ByteArray = error("Oversized records must never reach decryption")
        }
        val issues = mutableListOf<LocalOperationalIssue>()
        assertTrue(DirectBootSampleBuffer(file, cipher).drain({ issue, _ -> issues.add(issue) }) {
            error("No sample should persist")
        })
        assertEquals(listOf(LocalOperationalIssue.DIRECT_BOOT_CORRUPT_RECORD), issues)
    }

    @Test fun missingKeyKeepsTheBuffer() {
        val file = collectWhileLocked("a")
        val bytes = file.readBytes()
        val missingKey = object : DirectBootRecordCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray = error("unused")
            override fun decrypt(blob: ByteArray): ByteArray = throw KeyStoreException("Direct-boot buffer key is missing")
        }
        assertTrue(DirectBootSampleBuffer(file, missingKey).drain({ _, _ -> }) { error("nothing is readable without the key") })
        assertArrayEquals(bytes, quarantined().single().readBytes())
    }

    @Test fun refusedStorageKeepsTheFileForARetry() {
        val file = collectWhileLocked("a")
        assertFalse(onPersistenceWorker { StorageAdmission.allowed(context, 0) })
        assertFalse(onPersistenceWorker { DirectBootDrainWorker.drain(context) })
        assertTrue("an unpersisted buffer survives for the next drain", file.length() > 0)
    }
}
