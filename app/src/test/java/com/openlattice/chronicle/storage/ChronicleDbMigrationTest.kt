package com.openlattice.chronicle.storage

import android.app.Application
import android.content.Context
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CompletableFuture
import com.openlattice.chronicle.api.MobileEnrollmentManifest
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.HealthConnectRecordType
import com.openlattice.chronicle.collection.state.PendingCollectionAckRecord
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.upload.holdUnknownDecision
import com.openlattice.chronicle.services.upload.recordDecisionDelivery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ChronicleDbMigrationTest {
    @get:Rule val migrations = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), ChronicleDb::class.java)
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val largeQueueRows = 100_000
    private val version1Payload = ByteArray(256) { it.toByte() }

    @Test fun versions101And102KeepMixedUsageWithoutZoneProvenance() = verifyMixedUsageUpgrade(8)

    @Test fun versions103And104KeepMixedUsageWithZoneProvenance() = verifyMixedUsageUpgrade(10)

    /** A later decision cannot authorize an older mixed queue under the new data types. */
    private fun verifyMixedUsageUpgrade(version: Int) {
        val name = "mixed-usage-upgrade-$version"
        val zone = if (version == 8) "" else ",\"timezoneProvenance\":\"reported_at_read\""
        // Use the old serialized form, independent of the installed build's queue writer.
        val bytes = """[
            {"@class":"com.openlattice.chronicle.models.ExtractedUsageEvent","appPackageName":"org.example",
             "interactionType":"Activity Resumed","eventType":1,"timestamp":"2026-12-08T10:00:00-03:00",
             "timezone":"America/Santiago","user":"Study participant","applicationLabel":"Example",
             "activityClass":"org.example.Main","clientEventId":"00000000-0000-4000-8000-000000000001",
             "usageIdentityVersion":2,"uncertainReread":false$zone},
            {"@class":"com.openlattice.chronicle.models.ExtractedUsageEvent","appPackageName":"android",
             "interactionType":"Device Shutdown","eventType":26,"timestamp":"2026-12-08T10:01:00-03:00",
             "timezone":"America/Santiago","user":"","applicationLabel":"Android","activityClass":null,
             "clientEventId":"00000000-0000-4000-8000-000000000002","usageIdentityVersion":2,
             "uncertainReread":false$zone}
        ]""".trimIndent().toByteArray()
        migrations.createDatabase(name, version).use { db ->
            db.execSQL("INSERT INTO upload_servers (name, url, studyId, participantId, sourceRandomDeviceId, enabled, " +
                "consecutiveFailures, sensorConsecutiveFailures, batteryConsecutiveFailures, usageUploadSuccessCount, " +
                "usageUploadFailureCount, sensorUploadSuccessCount, sensorUploadFailureCount, batteryUploadSuccessCount, " +
                "batteryUploadFailureCount, lastUploadedTimestamp, lastUploadedQueueId, createdAt) VALUES " +
                "('s', 'https://research.example.org', '$STUDY', 'p', 'device', 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 'then')")
            db.execSQL("INSERT INTO dataQueue (writeTimestamp, id, data) VALUES (123, 9, ?)", arrayOf(bytes))
            db.execSQL("INSERT INTO upload_queue_evidence (payloadType,rowId,settingsVersion,decisionSeq,queuedByServerMillis) " +
                "VALUES ('USAGE','123:9',5,4,1796734900000)")
        }
        val room = ChronicleDb.buildRoomInstance(context, FrameworkSQLiteOpenHelperFactory(), name)
        try {
            CompletableFuture.runAsync {
                val server = checkNotNull(room.uploadServerDao().getConfiguredServer())
                val queue = room.queueEntryData()
                room.recordDecisionDelivery(server, 5, 5)
                assertTrue(queue.getUploadEntriesAfter(0, 0, 10).isEmpty())
                assertEquals(0, count(room.openHelper.readableDatabase, "system_event_samples"))
                assertEquals(0, count(room.openHelper.readableDatabase, "in_app_section_samples"))
                assertEquals(UploadQueueEvidence("USAGE", "123:9", 5, 4, 1796734900000L),
                    room.uploadQueueEvidenceDao().get("USAGE", listOf("123:9")).single())
                room.recordDecisionDelivery(server, 5, 4)
                val row = queue.getUploadEntriesAfter(0, 0, 10).single()
                assertTrue(bytes.contentEquals(row.data))
                val events = JsonSerializer.deserializeQueueEntry(row.data).filterIsInstance<ExtractedUsageEvent>()
                assertEquals(listOf(1, 26), events.map { it.eventType })
                assertEquals(if (version == 8) null else "reported_at_read", events.first().timezoneProvenance)
                assertEquals("org.example.Main", events.first().activityClass)
                assertEquals("Study participant", events.first().user)
            }.get()
        } finally { room.close() }
    }

    @Test fun sensorQueueUsesCaptureOrderAfterHoldsAndTypeExclusions() {
        val room = ChronicleDb.buildRoomInstance(context, FrameworkSQLiteOpenHelperFactory(), "sensor-picker")
        try {
            CompletableFuture.runAsync {
                val serverId = room.uploadServerDao().insert(UploadServerEntity(name = "test", url = "https://localhost",
                    studyId = "11111111-1111-1111-1111-111111111111", participantId = "p1", sourceRandomDeviceId = "d1"))
                val server = checkNotNull(room.uploadServerDao().getById(serverId))
                room.lifecycleStateDao().upsert(LifecycleStateEntity(QUEUE_CAPTURE_VERSION_KEY, "3", 1L))
                val sensors = room.sensorSampleDao()
                fun row(id: String, type: String = "light") =
                    SensorSampleEntry(id, type, "2026-01-01T00:00:00Z", "UTC", 1f, null, null, null, 3)
                sensors.insertAll(listOf(row("legacy")))
                val held = room.nextDecisionSeq()
                room.recordDecisionDelivery(server, 3, held)
                room.holdUnknownDecision(server, 3, held)
                sensors.insertAll(listOf(row("held")))
                val delivered = room.nextDecisionSeq()
                room.recordDecisionDelivery(server, 3, delivered)
                sensors.insertAll(listOf(row("excluded", "accelerometer"), row("z"), row("a"), row("m")))
                room.nextDecisionSeq()
                sensors.insertAll(listOf(row("pending")))
                val excluded = listOf("accelerometer")
                assertEquals(listOf("z", "a"), sensors.nextRowsWithSettings(2, excluded, true).map { it.id })
                assertEquals(listOf("z", "a", "m"), sensors.nextRowsWithSettings(10, excluded, true).map { it.id })
                assertEquals(listOf("legacy"), sensors.nextRowsWithSettings(10, excluded, false).map { it.id })
                assertEquals(7, sensors.count())
            }.get()
        } finally {
            room.close()
        }
    }

    @Test fun versionNineHoldsKeepTheirPayloadAndDoNotInventReplayEvidence() {
        val name = "backup-replay-upgrade"
        migrations.createDatabase(name, 9).use { db ->
            db.execSQL("INSERT INTO backup_payload VALUES('USAGE:old',',android_usage_events,',28,1,0,'t',5,4,X'0102')")
            db.execSQL("INSERT INTO backup_copy VALUES('USAGE:old','one',1,'1:2','00000000/00000001')")
        }
        migrations.runMigrationsAndValidate(name, ChronicleDb.VERSION, true, *ChronicleDb.ALL_MIGRATIONS.toTypedArray()).use { db ->
            db.query("""SELECT hex(payload),accepted FROM backup_payload JOIN backup_copy c USING(item)
                WHERE c.queueKey IS NULL AND c.queuedByServerMillis IS NULL AND c.captureClockEpoch IS NULL""").use {
                assertTrue(it.moveToFirst())
                assertEquals("0102", it.getString(0))
                assertEquals("00000000/00000001", it.getString(1))
            }
        }
    }

    @Test fun aPendingVersion4RowRetainsItsBytesAndHasNoInventedServerTime() {
        val name = "queued-clock-upgrade"
        migrations.createDatabase(name, 4).use { db ->
            db.execSQL("INSERT INTO dataQueue (writeTimestamp, id, data) VALUES (123, 9, X'0102')")
            db.execSQL("INSERT OR REPLACE INTO upload_queue_evidence (payloadType,rowId,settingsVersion,decisionSeq) " +
                "VALUES ('USAGE','123:9',5,4)")
        }
        val room = ChronicleDb.buildRoomInstance(context, FrameworkSQLiteOpenHelperFactory(), name)
        try {
            CompletableFuture.runAsync {
                val row = room.queueEntryData().getByKeys(listOf("123:9")).single()
                assertTrue(row.data.contentEquals(byteArrayOf(1, 2)))
                assertEquals(UploadQueueEvidence("USAGE", "123:9", 5, 4, null),
                    room.uploadQueueEvidenceDao().get("USAGE", listOf("123:9")).single())
            }.get()
        } finally { room.close() }
    }

    @Test fun aLargeVersion1QueueKeepsEveryPayloadByteAndEvidenceValue() {
        val name = "large-version-1"
        migrations.createDatabase(name, 1).use { db ->
            seedVersion1Queue(db, largeQueueRows, version1Payload)
        }
        migrations.runMigrationsAndValidate(name, ChronicleDb.VERSION, true, *ChronicleDb.ALL_MIGRATIONS.toTypedArray()).use { db ->
            db.query("SELECT q.writeTimestamp,q.id,q.data,e.settingsVersion,e.decisionSeq FROM dataQueue q " +
                "JOIN upload_queue_evidence e ON e.payloadType='USAGE' AND e.rowId=q.writeTimestamp || ':' || q.id " +
                "ORDER BY q.writeTimestamp").use { cursor ->
                repeat(largeQueueRows) { index ->
                    assertTrue(cursor.moveToNext())
                    assertEquals(index.toLong(), cursor.getLong(0))
                    assertEquals(index.toLong(), cursor.getLong(1))
                    assertTrue(version1Payload.contentEquals(cursor.getBlob(2)))
                    assertEquals(index % 17, cursor.getInt(3))
                    assertTrue(cursor.isNull(4))
                }
                assertTrue(!cursor.moveToNext())
            }
            assertEquals(largeQueueRows, count(db, "upload_queue_evidence"))
        }
    }

    /** Every exported version from the reset release on upgrades to the current schema and keeps queued rows. */
    @Test fun everyReleasedVersionUpgradesInPlaceAndKeepsQueuedRows() {
        for (version in 1..ChronicleDb.VERSION) {
            val name = "migration-$version"
            migrations.createDatabase(name, version).use { db ->
                db.execSQL("INSERT INTO dataQueue (writeTimestamp, id, data) VALUES (1, 2, X'5B5D')")
                db.execSQL("INSERT INTO sensor_samples (id, sensorType, timestamp, timezone) VALUES ('s', 'light', 't', 'UTC')")
            }
            migrations.runMigrationsAndValidate(name, ChronicleDb.VERSION, true, *ChronicleDb.ALL_MIGRATIONS.toTypedArray()).use { db ->
                assertEquals(1, count(db, "dataQueue"))
                assertEquals(1, count(db, "sensor_samples"))
            }
            val room = ChronicleDb.buildRoomInstance(context, FrameworkSQLiteOpenHelperFactory(), name)
            try { assertEquals(ChronicleDb.VERSION, room.openHelper.writableDatabase.version) } finally { room.close() }
        }
    }

    @Test fun snapshotClockEvidenceSurvivesReopenAndBuild92RowsStayUnobserved() {
        val name = "snapshot-clock-evidence"
        migrations.createDatabase(name, 6).use { db ->
            db.execSQL("INSERT INTO upload_queue_evidence (payloadType,rowId,settingsVersion,decisionSeq,queuedByServerMillis) " +
                "VALUES ('BATTERY','legacy',7,12,200)")
        }
        val room = ChronicleDb.buildRoomInstance(context, FrameworkSQLiteOpenHelperFactory(), name)
        val observed = UploadQueueEvidence("BATTERY", "observed", 7, 12, 200, 100, 101, "measured")
        try {
            CompletableFuture.runAsync { room.uploadQueueEvidenceDao().put(listOf(observed)) }.get()
        } finally { room.close() }
        val reopened = ChronicleDb.buildRoomInstance(context, FrameworkSQLiteOpenHelperFactory(), name)
        try {
            val rows = CompletableFuture.supplyAsync {
                reopened.uploadQueueEvidenceDao().get("BATTERY", listOf("legacy", "observed"))
            }.get().associateBy { it.rowId }
            assertEquals(UploadQueueEvidence("BATTERY", "legacy", 7, 12, 200), rows["legacy"])
            assertEquals(observed, rows["observed"])
        } finally { reopened.close() }
    }

    /** Producer metadata is an additive column; unknown released captures must remain unknown. */
    @Test fun version3BatteryRowsStayUnknownAndNewProducerVersionsSurviveReopen() {
        val name = "battery-provenance"
        migrations.createDatabase(name, 3).use { db ->
            db.execSQL("INSERT INTO battery_samples (id, timestamp, timezone, levelPercent, chargingState, plugType, " +
                "temperatureDeciC, voltageMillivolts, health) VALUES ('legacy', '2026-10-01T12:00:00.000Z', " +
                "'UTC', 50, 'CHARGING', 'AC', 300, 4000, 'GOOD')")
        }
        migrations.runMigrationsAndValidate(name, 4, true, *ChronicleDb.ALL_MIGRATIONS.toTypedArray()).use { db ->
            db.query("SELECT producerVersion FROM battery_samples WHERE id='legacy'").use {
                assertTrue(it.moveToFirst()); assertTrue(it.isNull(0))
            }
        }
        val row = BatterySampleEntry("new", "2026-11-01T12:00:00.000Z", "UTC", 50, "CHARGING", "AC", 300, 4000,
            "GOOD", producerVersion = "2026.11.01 (81)")
        val room = ChronicleDb.buildRoomInstance(context, FrameworkSQLiteOpenHelperFactory(), name)
        try {
            CompletableFuture.runAsync { room.batterySampleDao().insertAll(listOf(row)) }.get()
        } finally { room.close() }
        val reopened = ChronicleDb.buildRoomInstance(context, FrameworkSQLiteOpenHelperFactory(), name)
        try {
            val saved = CompletableFuture.supplyAsync { reopened.batterySampleDao().getByIds(listOf("legacy", "new")) }.get()
                .associateBy { it.id }
            assertEquals(null, saved.getValue("legacy").producerVersion)
            assertEquals(row, saved.getValue("new"))
        } finally { reopened.close() }
    }

    @Test fun sensorClockEvidenceSurvivesReopenAndLegacyRowsStayUnobserved() {
        val name = "sensor-clock-evidence"
        val timestamp = "2026-10-01T12:00:00.000Z"
        migrations.createDatabase(name, 5).use { db ->
            db.execSQL("INSERT INTO sensor_samples (id, sensorType, timestamp, timezone) VALUES ('legacy', 'light', ?, 'UTC')",
                arrayOf(timestamp))
        }
        val observed = SensorSampleEntry("observed", "light", timestamp, "UTC", 2f, null, null, null, 1,
            serverCaptureStartMillis = 100, serverCaptureEndMillis = 101, captureClockEpoch = "observed-clock")
        val room = ChronicleDb.buildRoomInstance(context, FrameworkSQLiteOpenHelperFactory(), name)
        try {
            CompletableFuture.runAsync { room.sensorSampleDao().insertAll(listOf(observed)) }.get()
        } finally { room.close() }
        val reopened = ChronicleDb.buildRoomInstance(context, FrameworkSQLiteOpenHelperFactory(), name)
        try {
            val rows = CompletableFuture.supplyAsync { reopened.sensorSampleDao().getOldest(10) }.get().associateBy { it.id }
            assertEquals(observed, rows.getValue("observed"))
            assertEquals(SensorSampleEntry("legacy", "light", timestamp, "UTC", null, null, null, null, null),
                rows.getValue("legacy"))
        } finally { reopened.close() }
    }

    /** Play build 79's queued evidence and decisions survive the decision-sequence upgrade; new captures carry the sequence. */
    @Test fun version1EvidenceAndDecisionsSurviveAndNewCapturesCarryTheDecisionSequence() {
        val name = "decision-seq"
        migrations.createDatabase(name, 1).use { db ->
            db.execSQL("INSERT INTO sensor_samples (id, sensorType, timestamp, timezone) VALUES ('old', 'light', 't', 'UTC')")
            db.execSQL("INSERT INTO upload_queue_evidence (payloadType, rowId, settingsVersion, heldVersion) VALUES ('SENSOR', 'old', 3, 4)")
            db.execSQL("INSERT INTO collection_module_state VALUES ('usage_events', 1, 'ACCEPTED', 5, 0, 3, 'snapshot', 'hold_pending')")
        }
        migrations.runMigrationsAndValidate(name, 2, true, *ChronicleDb.ALL_MIGRATIONS.toTypedArray()).close()
        val room = ChronicleDb.buildRoomInstance(context, FrameworkSQLiteOpenHelperFactory(), name)
        try {
            val db = room.openHelper.writableDatabase
            db.query("SELECT settingsVersion, decisionSeq FROM upload_queue_evidence WHERE rowId = 'old'").use {
                assertTrue(it.moveToFirst()); assertEquals(3, it.getInt(0)); assertTrue(it.isNull(1))
            }
            db.query("SELECT decision, appliedVersion FROM collection_module_state").use {
                assertTrue(it.moveToFirst()); assertEquals("ACCEPTED", it.getString(0)); assertEquals(3, it.getInt(1))
            }
            val captured = CompletableFuture.supplyAsync {
                assertEquals(1L, room.nextDecisionSeq())
                room.sensorSampleDao().insertAll(listOf(SensorSampleEntry("new", "light", "t", "UTC", 1f, 2f, 3f, null, 3)))
                val sensors = room.sensorSampleDao()
                assertEquals(listOf("old"), sensors.nextRowsWithSettings(10, emptyList(), sequenced = false).map { it.id })
                val serverId = room.uploadServerDao().insert(UploadServerEntity(name = "test", url = "https://localhost",
                    studyId = "11111111-1111-1111-1111-111111111111", participantId = "p1", sourceRandomDeviceId = "d1"))
                assertTrue(sensors.nextRowsWithSettings(10, emptyList(), sequenced = true).isEmpty())
                room.recordDecisionDelivery(checkNotNull(room.uploadServerDao().getById(serverId)), 3, 1)
                assertEquals(listOf("new"), sensors.nextRowsWithSettings(10, emptyList(), sequenced = true).map { it.id })
                room.uploadQueueEvidenceDao().get(UploadQueueTable.SENSOR.name, listOf("new")).single().decisionSeq
            }.get()
            assertEquals(1L, captured)
        } finally {
            room.close()
        }
    }

    /**
     * Version 3: queued selections get their decision order from the order they were made in, and
     * stored battery and diagnostic times take the one sortable form, so text order becomes time order. A sent pending
     * enrollment keeps its attempt and loses the phone-clock expiry and replay deadline.
     */
    @Test fun version2SelectionsAndTimesTakeTheirVersion3Form() {
        val name = "stored-order"
        migrations.createDatabase(name, 2).use { db ->
            db.execSQL("INSERT INTO userQueue (writeTimestamp, user) VALUES (300, 'later'), (100, 'earlier')")
            for ((id, at) in listOf("minute" to "2023-11-14T22:14Z", "santiago" to "2023-11-14T19:14:00.001-03:00")) {
                db.execSQL("INSERT INTO battery_samples (id, timestamp, timezone, levelPercent, chargingState, plugType, " +
                    "temperatureDeciC, voltageMillivolts, health) VALUES ('$id', '$at', 'UTC', 50, 'CHARGING', 'AC', 300, 4000, 'GOOD')")
            }
            db.execSQL("INSERT INTO upload_diagnostics (id, day, moduleFamily, issueCode, count, firstOccurredAt, lastOccurredAt, " +
                "deliveryState, sealedForUpload) VALUES ('d', '2026-10-28', 'USAGE', 'TIMEOUT', 1, '2026-10-28T10:00:00-03:00', " +
                "'2026-10-28T10:00Z', 'PENDING', 0)")
            db.execSQL("INSERT INTO upload_servers (name, url, studyId, participantId, sourceRandomDeviceId, " +
                "enrollmentSetupComplete, pendingEnrollmentAttemptId, pendingEnrollmentInviteExpiresAtEpochMillis, " +
                "pendingEnrollmentFirstRequestAtEpochMillis, pendingEnrollmentReplayDeadlineEpochMillis, enabled, " +
                "consecutiveFailures, sensorConsecutiveFailures, batteryConsecutiveFailures, usageUploadSuccessCount, " +
                "usageUploadFailureCount, sensorUploadSuccessCount, sensorUploadFailureCount, batteryUploadSuccessCount, " +
                "batteryUploadFailureCount, lastUploadedTimestamp, lastUploadedQueueId, createdAt, " +
                SENT_PENDING.keys.joinToString() + ") VALUES ('s', 'https://s', " +
                "'study', 'p', 'device', 0, 'attempt', 10, 20, 30, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 'now', " +
                SENT_PENDING.values.joinToString { "'$it'" } + ")")
        }
        migrations.runMigrationsAndValidate(name, 3, true, *ChronicleDb.ALL_MIGRATIONS.toTypedArray()).use { db ->
            db.query("SELECT * FROM upload_servers").use {
                assertTrue(it.moveToFirst())
                assertEquals("attempt", it.getString(it.getColumnIndexOrThrow("pendingEnrollmentAttemptId")))
                assertEquals(20L, it.getLong(it.getColumnIndexOrThrow("pendingEnrollmentFirstRequestAtEpochMillis")))
                assertEquals("device", it.getString(it.getColumnIndexOrThrow("sourceRandomDeviceId")))
                assertEquals(-1, it.getColumnIndex("pendingEnrollmentInviteExpiresAtEpochMillis"))
                assertEquals(-1, it.getColumnIndex("pendingEnrollmentReplayDeadlineEpochMillis"))
                // Everything the replay of a sent attempt binds to crosses the upgrade unchanged.
                assertEquals(SENT_PENDING, SENT_PENDING.keys.associateWith { column -> it.getString(it.getColumnIndexOrThrow(column)) })
                assertTrue(it.isNull(it.getColumnIndexOrThrow("apiKey")))
            }
            db.query("SELECT user, seq FROM userQueue ORDER BY seq").use {
                val rows = generateSequence { if (it.moveToNext()) it.getString(0) to it.getLong(1) else null }.toList()
                assertEquals(listOf("earlier" to 1L, "later" to 2L), rows)
            }
            db.query("SELECT timestamp FROM battery_samples ORDER BY timestamp").use {
                val rows = generateSequence { if (it.moveToNext()) it.getString(0) else null }.toList()
                assertEquals(listOf("2023-11-14T22:14:00.000Z", "2023-11-14T22:14:00.001Z"), rows)
            }
            db.query("SELECT firstOccurredAt, lastOccurredAt FROM upload_diagnostics").use {
                assertTrue(it.moveToFirst())
                assertEquals("2026-10-28T13:00:00.000Z", it.getString(0))
                assertEquals("2026-10-28T10:00:00.000Z", it.getString(1))
            }
        }
    }

    /**
     * Version 8: the module ids builds through Android 95 stored become per-platform source ids, so the participant's
     * decisions, queued acknowledgments and the accepted manifest carry over to the new contract. A dropped id
     * (gaze_tracking) is removed; the manifest reads back as schema 2 with the android projection.
     */
    @Test fun version7ModuleIdsCarryOverAsSourceIds() {
        val name = "source-ids"
        migrations.createDatabase(name, 7).use { seedVersion7SourceIds(it) }
        migrations.runMigrationsAndValidate(name, 8, true, *ChronicleDb.ALL_MIGRATIONS.toTypedArray()).use { db ->
            db.query("SELECT moduleId, decision FROM collection_module_state ORDER BY moduleId").use {
                val rows = generateSequence { if (it.moveToNext()) it.getString(0) to it.getString(1) else null }.toList()
                assertEquals(listOf("android_battery" to "DECLINED", "android_sleep_segments" to "UNDECIDED",
                    "android_usage_events" to "ACCEPTED"), rows)
            }
            assertServerCarriesSourceIds(db)
            assertAcksCarrySourceIds(db)
        }
    }

    /** A database from a pre-reset release is never dropped: Room refuses it and the rows stay for recovery. */
    @Test fun aPreResetDatabaseIsRefusedAndPreserved() {
        val name = "pre-reset"
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE dataQueue (writeTimestamp INTEGER NOT NULL, id INTEGER NOT NULL, data BLOB, PRIMARY KEY(id))")
            db.execSQL("INSERT INTO dataQueue (writeTimestamp, id, data) VALUES (1, 2, X'5B5D')")
            db.version = PRE_RESET_VERSION
        }
        assertEquals(LocalStoreRecoveryReason.LOCAL_SCHEMA_REPLACED, refusal(name).recoveryReason)
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            assertEquals(PRE_RESET_VERSION, db.version)
            db.rawQuery("SELECT COUNT(*) FROM dataQueue", null).use { it.moveToFirst(); assertEquals(1, it.getInt(0)) }
        }
    }

    /** Play v78 shipped version 1 with another identity hash; Room refuses it and the participant is told why. */
    @Test fun aSameVersionDatabaseFromAnotherBuildIsReportedAsAnAppUpdateReset() {
        val name = "foreign-identity"
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            db.execSQL("INSERT INTO room_master_table (id, identity_hash) VALUES (42, '${"0".repeat(32)}')")
            db.execSQL("CREATE TABLE dataQueue (writeTimestamp INTEGER NOT NULL, id INTEGER NOT NULL, data BLOB, PRIMARY KEY(id))")
            db.execSQL("INSERT INTO dataQueue (writeTimestamp, id, data) VALUES (1, 2, X'5B5D')")
            db.version = ChronicleDb.VERSION
        }
        assertEquals(LocalStoreRecoveryReason.LOCAL_SCHEMA_REPLACED, refusal(name).recoveryReason)
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM dataQueue", null).use { it.moveToFirst(); assertEquals(1, it.getInt(0)) }
        }
    }

    /**
     * An installed phone opens its store only while its version keeps the identity it shipped with. A schema
     * change therefore needs a new version and a Migration, never a regenerated file at a published version.
     */
    @Test fun everyPublishedSchemaVersionKeepsTheIdentityItShippedWith() {
        for ((version, identity) in PUBLISHED_IDENTITY) {
            val schema = JSONObject(requireNotNull(javaClass.getResourceAsStream("/${ChronicleDb::class.java.name}/$version.json"))
                .bufferedReader().use { it.readText() })
            assertEquals("schema $version", identity, schema.getJSONObject("database").getString("identityHash"))
        }
        assertTrue(ChronicleDb.VERSION >= PUBLISHED_IDENTITY.keys.max())
    }

    /** A version-7 database with module decisions, a pending server enrollment and queued acknowledgments by module id. */
    private fun seedVersion7SourceIds(db: SupportSQLiteDatabase) {
        val oldAck = JSONObject()
            .put("serverId", 1).put("studyId", STUDY).put("participantId", "p").put("sourceRandomDeviceId", "device")
            .put("acceptedModuleIds", org.json.JSONArray(listOf("usage_events", "battery_telemetry", "upload_telemetry")))
            .put("declinedModuleIds", org.json.JSONArray(listOf("in_app_activity_class")))
            .put("unavailableModuleIds", org.json.JSONArray(listOf("sensor_gyroscope")))
            .put("trigger", "ENROLLMENT").put("acknowledgedAt", "2026-12-01T10:00:00-03:00").put("settingsVersion", 4)
            .put("disclosureVersion", "consent-1").put("manifestDigest", "a".repeat(64)).put("appVersion", "95")
            .put("decisionSeq", 3)
        for ((module, decision) in listOf("usage_events" to "ACCEPTED", "battery_telemetry" to "DECLINED",
                "sleep" to "UNDECIDED", "gaze_tracking" to "UNDECIDED")) {
            db.execSQL("INSERT INTO collection_module_state (moduleId, serverEnabled, decision, decidedAtEpochMillis, " +
                "requiredApplied, appliedVersion) VALUES ('$module', 1, '$decision', 5, 1, 4)")
        }
        db.execSQL("INSERT INTO upload_servers (name, url, studyId, participantId, sourceRandomDeviceId, enabled, " +
            "consecutiveFailures, sensorConsecutiveFailures, batteryConsecutiveFailures, usageUploadSuccessCount, " +
            "usageUploadFailureCount, sensorUploadSuccessCount, sensorUploadFailureCount, batteryUploadSuccessCount, " +
            "batteryUploadFailureCount, lastUploadedTimestamp, lastUploadedQueueId, createdAt, manifestDigest, " +
            "disclosureVersion, studyDisclosureJson, pendingAcceptedModuleIds, pendingDeclinedModuleIds, " +
            "pendingUnavailableModuleIds) VALUES ('s', 'https://research.example.org', '${STUDY}', 'p', 'device', 1, " +
            "0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 'now', '${"a".repeat(64)}', 'consent-1', ?, ?, ?, ?)",
            arrayOf(VERSION_1_MANIFEST, "upload_telemetry\nusage_events\ntime_use_diary", "in_app_activity_class",
                "sensor_gyroscope"))
        db.execSQL("INSERT INTO pending_collection_acks (sequence, stableKey, record) VALUES (1, 'old-key', ?)",
            arrayOf(oldAck.toString()))
        db.execSQL("INSERT INTO lifecycle_state (`key`, value, observedAt) VALUES ('enrollment_ack:e', ?, 1), " +
            "('enrollment_ack:e:delivered', 'enrollment_ack:e', 2)", arrayOf(oldAck.toString()))
    }

    /** The pending decisions, the accepted manifest and its digest on the upload server, read with source ids. */
    private fun assertServerCarriesSourceIds(db: SupportSQLiteDatabase) {
        db.query("SELECT pendingAcceptedModuleIds, pendingDeclinedModuleIds, pendingUnavailableModuleIds, " +
            "studyDisclosureJson, manifestDigest FROM upload_servers").use {
            assertTrue(it.moveToFirst())
            assertEquals("android_upload_diagnostics\nandroid_usage_events", it.getString(0))
            assertEquals("android_usage_events_activity_class", it.getString(1))
            assertEquals("android_sensor_gyroscope", it.getString(2))
            val manifest = requireNotNull(ChronicleJson.moshi
                .adapter(MobileEnrollmentManifest::class.java).fromJson(it.getString(3)))
            assertEquals(2, manifest.schemaVersion)
            assertEquals(4, manifest.collectionSettings.settingsVersion)
            val sources = manifest.collectionSettings.sources
            assertEquals(setOf(AndroidCollectionSource.USAGE_EVENTS,
                AndroidCollectionSource.BATTERY,
                AndroidCollectionSource.HEALTH_CONNECT), sources.keys)
            val usage = sources.getValue(AndroidCollectionSource.USAGE_EVENTS)
            assertTrue(usage.enabled && usage.required)
            assertEquals(2, usage.consentEpoch)
            // A cadence on a source that does not accept one is dropped; the battery keeps its own.
            assertEquals(null, usage.collectionCadence)
            assertEquals(3600L, sources.getValue(AndroidCollectionSource.BATTERY)
                .collectionCadence?.intervalSeconds)
            assertEquals(setOf(HealthConnectRecordType.STEPS),
                sources.getValue(AndroidCollectionSource.HEALTH_CONNECT)
                    .healthConnectRecordTypes)
            // The digest names what the participant reviewed and is kept.
            assertEquals("a".repeat(64), it.getString(4))
        }
    }

    /** The queued acknowledgment and the enrollment receipt, read with source ids. */
    private fun assertAcksCarrySourceIds(db: SupportSQLiteDatabase) {
        db.query("SELECT stableKey, record FROM pending_collection_acks").use {
            assertTrue(it.moveToFirst())
            val record = requireNotNull(JsonSerializer
                .fromJson<PendingCollectionAckRecord>(it.getString(1)))
            assertEquals(listOf("android_battery", "android_upload_diagnostics", "android_usage_events"),
                record.acceptedSourceIds)
            assertEquals(listOf("android_usage_events_activity_class"), record.declinedSourceIds)
            assertEquals(listOf("android_sensor_gyroscope"), record.unavailableSourceIds)
            assertEquals(3L, record.decisionSeq)
            assertEquals(record.stableKey(), it.getString(0))
        }
        db.query("SELECT `key`, value FROM lifecycle_state ORDER BY `key`").use {
            assertTrue(it.moveToNext())
            val receipt = requireNotNull(JsonSerializer
                .fromJson<PendingCollectionAckRecord>(it.getString(1)))
            assertEquals(listOf("android_battery", "android_upload_diagnostics", "android_usage_events"),
                receipt.acceptedSourceIds)
            assertTrue(it.moveToNext())
            assertEquals("enrollment_ack:e", it.getString(1))
        }
    }

    private fun refusal(name: String): LocalStoreRecoveryRequiredException {
        val room = ChronicleDb.buildRoomInstance(context, FrameworkSQLiteOpenHelperFactory(), name)
        try {
            return assertThrows(LocalStoreRecoveryRequiredException::class.java) { room.openHelper.writableDatabase }
        } finally {
            room.close()
        }
    }

    private fun count(db: SupportSQLiteDatabase, from: String): Int =
        db.query("SELECT COUNT(*) FROM $from").use { it.moveToFirst(); it.getInt(0) }

    private companion object {
        /** A version above the reset release's, which Room can only reach by a downgrade it refuses. */
        const val PRE_RESET_VERSION = ChronicleDb.VERSION + 1

        /** A sent pending enrollment's replay binding and accepted-scope fields, as build 79 stored them. */
        val SENT_PENDING = linkedMapOf(
            "pendingEnrollmentAccessCode" to "one-time-code",
            "pendingProposedApiKey" to "ck_AAAAAAAA_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "pendingEnrollmentSourceDeviceJson" to "{\"device\":\"device\",\"model\":\"Pixel\"}",
            "manifestDigest" to "a".repeat(64),
            "studyDisclosureJson" to "{\"manifest\":\"pilot\"}",
            "disclosureVersion" to "v1",
            "reservationNonce" to "owner",
            "pendingAcceptedModuleIds" to "usage_events\nuser_identification",
            "pendingDeclinedModuleIds" to "battery_telemetry",
            "pendingUnavailableModuleIds" to "sensor_gyroscope",
        )

        const val STUDY = "00000000-0000-0000-0000-000000000001"

        /** The accepted manifest as builds through Android 95 stored it: schema 1, module ids, settings version 2. */
        val VERSION_1_MANIFEST: String = JSONObject(mapOf(
            "schemaVersion" to 1,
            "serverOrigin" to "https://research.example.org",
            "studyId" to STUDY,
            "participantId" to "p",
            "studyTitle" to "Example Study",
            "studyDescription" to "A study of daily routines.",
            "participantPolicy" to JSONObject(mapOf("responsibleInstitution" to "Example Research Institute",
                "serverOperator" to "Example Research Institute", "researchContact" to "study-team@example.org",
                "purpose" to "Study daily routines.", "expectedDuration" to "Twelve weeks",
                "procedures" to "Chronicle collects approved modules.",
                "foreseeableRisks" to "Daily patterns may be sensitive.", "expectedBenefits" to "None promised.",
                "dataUseAndSharing" to "Coded data.", "retentionAndDeletion" to "Seven years.",
                "privacyPolicyUrl" to "https://research.example.org/privacy",
                "withdrawalUrl" to "https://research.example.org/withdraw", "consentDocumentUrl" to JSONObject.NULL,
                "version" to "consent-1", "effectiveAt" to "2026-08-17T00:00:00Z")),
            "collectionSettings" to JSONObject(mapOf(
                "modules" to JSONObject(mapOf(
                    "usage_events" to JSONObject(mapOf("enabled" to true, "required" to true, "consentEpoch" to 2,
                        "collectionCadence" to JSONObject(mapOf("intervalSeconds" to 900, "jitterSeconds" to 0)),
                        "sensorPolicy" to JSONObject.NULL, "interactionPolicy" to JSONObject.NULL,
                        "healthConnectRecordTypes" to org.json.JSONArray())),
                    "battery_telemetry" to JSONObject(mapOf("enabled" to true, "required" to false,
                        "collectionCadence" to JSONObject(mapOf("intervalSeconds" to 3600, "jitterSeconds" to 0)))),
                    "health_connect" to JSONObject(mapOf("enabled" to false,
                        "healthConnectRecordTypes" to org.json.JSONArray(listOf("steps")))),
                    "gaze_tracking" to JSONObject(mapOf("enabled" to false)),
                )),
                "version" to 2,
                "settingsVersion" to 4,
            )),
            "settingsVersion" to 4,
            "issuedAt" to "2026-08-17T12:00:00Z",
            "expiresAt" to "2026-08-17T12:10:00Z",
            "withdrawalMode" to "ERASE",
        )).toString()

        /** Room identity hash per database version a published build shipped; add one per new version. */
        val PUBLISHED_IDENTITY = mapOf(
            1 to "9849a9acec16ee94bc14c7aa7141a56f", // Play build 79
            3 to "661aab10ad3e82bc5f0ce552e7f5b599", // Play build 80
            5 to "d201f470a08b888d2f696735b34ff87f", // Play build 88
            6 to "fb9bf469f8c23186930adb556425f1c4", // Play build 90
            7 to "29977eb91fe201bd99ca362237e5ad53", // Play build 93
            8 to "29977eb91fe201bd99ca362237e5ad53", // Play build 97
            10 to "b0f4e003316b4ef1f50fdff758b01ea4", // Play build 103
            11 to "0f3215c889a6c3c0a64283a06979ff68", // Play-signed 106 (private), first Internal rollout 107
        )
    }
}

/** Queued usage rows in the version-1 schema, each with its held-version evidence. */
internal fun seedVersion1Queue(db: SupportSQLiteDatabase, rows: Int, payload: ByteArray) {
    db.beginTransaction()
    try {
        db.compileStatement("INSERT INTO dataQueue (writeTimestamp,id,data) VALUES (?,?,?)").use { queue ->
            db.compileStatement("INSERT INTO upload_queue_evidence (payloadType,rowId,settingsVersion,heldVersion) " +
                "VALUES ('USAGE',?,?,99)").use { evidence ->
                repeat(rows) { index ->
                    queue.bindLong(1, index.toLong()); queue.bindLong(2, index.toLong()); queue.bindBlob(3, payload)
                    queue.executeInsert()
                    evidence.bindString(1, "$index:$index"); evidence.bindLong(2, (index % 17).toLong())
                    evidence.executeInsert()
                }
            }
        }
        db.setTransactionSuccessful()
    } finally { db.endTransaction() }
}
