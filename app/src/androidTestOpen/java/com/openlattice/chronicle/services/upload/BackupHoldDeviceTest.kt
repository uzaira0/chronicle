package com.openlattice.chronicle.services.upload

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_ACCELEROMETER
import com.openlattice.chronicle.collection.AndroidCollectionSource.SENSOR_LIGHT
import com.openlattice.chronicle.collection.AndroidCollectionSource.USAGE_EVENTS
import com.openlattice.chronicle.services.sensors.SensorBursts
import com.openlattice.chronicle.services.sensors.toAndroidSensorSample
import com.openlattice.chronicle.sensor.SensorUpload
import com.openlattice.chronicle.storage.CollectionModuleStateEntity
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.serializeMalformedRow
import com.openlattice.chronicle.android.fromInteractionType
import com.openlattice.chronicle.api.ChronicleStudyApi
import com.openlattice.chronicle.api.RestrictedChronicleStudyApi
import com.openlattice.chronicle.collection.CollectionUploadEvidence
import com.openlattice.chronicle.collection.state.QueueCaptureWindows
import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.ChronicleCallAdapterFactory
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.UploadQueueEvidence
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.storage.QueueEntry
import com.openlattice.chronicle.storage.UploadServerEntity
import com.openlattice.chronicle.storage.queueKey
import java.io.File
import java.time.OffsetDateTime
import java.util.UUID
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

@RunWith(AndroidJUnit4::class)
class BackupHoldDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val name = "backup-hold-${UUID.randomUUID()}.db"
    // Synthetic identity, never enrolled. Only the replay fixture saves it in its own database.
    private val server = UploadServerEntity(id = 1, name = "fixture", url = "https://example.invalid",
        studyId = "synthetic", participantId = "fixture", sourceRandomDeviceId = "fixture")

    private fun open(block: ChronicleDb.() -> Unit) {
        val db = ChronicleDb.openEncryptedDatabase(context, name)
        try {
            db.block()
        } finally {
            db.close()
        }
    }

    private fun ChronicleDb.number(statement: String) = openHelper.readableDatabase.query(statement).use {
        check(it.moveToFirst())
        it.getInt(0)
    }

    private fun ChronicleDb.interruptPressureRelease(mark: BackupResponse) {
        runInTransaction {
            val holds = BackupHolds(this, server)
            val covered = mark.copy(boundary = "00000000/00000100")
            holds.observe(mark.copy(boundary = mark.accepted), upload = false)
            holds.settle()
            assertEquals(2, number("SELECT count(*) FROM backup_copy"))
            holds.observe(covered, upload = false)
            holds.settle()
            assertEquals(1, number("SELECT count(*) FROM backup_payload"))
        }
        assertThrows(IllegalStateException::class.java) {
            runInTransaction {
                assertEquals(1, releasePage(pressure = true))
                error("interrupt before commit")
            }
        }
    }

    @Test fun encryptedQueuePreservesAcceptanceAndAccountsForPressureAcrossReopens() {
        val mark = BackupResponse("12:3", "00000000/000000FF", null, false)
        val rows = listOf(100L, 50L, 200L).map { QueueEntry(it, it, "synthetic-$it".toByteArray()) }
        open {
            collectionModuleStateDao().upsert(CollectionModuleStateEntity(
                AndroidCollectionSource.UPLOAD_DIAGNOSTICS.id, true, "ACCEPTED", null, false, 1))
            openHelper.readableDatabase.query("PRAGMA cipher_version").use {
                assertTrue(it.moveToFirst() && it.getString(0).isNotBlank())
            }
            val queue = queueEntryData()
            rows.forEach { queue.insertEntry(it) }
            val captured = queue.getNextEntries(3)
            assertEquals(rows.map { it.id }, captured.map { it.id })
            runInTransaction {
                val holds = BackupHolds(this, server)
                captured.take(2).forEachIndexed { index, row ->
                    val receipt = if (index == 0) mark else mark.copy(accepted = "00000000/00000101")
                    assertTrue(holds.observe(receipt, upload = true))
                    holds.save(BackupRow("USAGE:${row.id}", "USAGE:${row.queueKey}", 0, listOf(USAGE_EVENTS)),
                        "2026-01-01T00:00:10Z", row.data, 1, 2, receipt)
                    queue.deleteEntry(row)
                }
                holds.settle()
            }
        }
        open {
            interruptPressureRelease(mark)
        }
        open {
            assertEquals(0, number("SELECT count(*) FROM release_span"))
            assertEquals(0, number("SELECT count(*) FROM release_count"))
            openHelper.readableDatabase.query("SELECT payload FROM backup_payload WHERE item='USAGE:50'").use {
                assertTrue(it.moveToFirst())
                assertArrayEquals(rows[1].data, it.getBlob(0))
            }
            runInTransaction { assertEquals(1, releasePage(pressure = true)) }
        }
        open {
            assertEquals(0, number("SELECT count(*) FROM backup_payload"))
            assertEquals(0, number("SELECT count(*) FROM backup_copy"))
            assertEquals(1, number("SELECT count(*) FROM release_span"))
            assertEquals(1, number("SELECT releasedUnconfirmed FROM release_count"))
            assertEquals(listOf(rows.last()), queueEntryData().getNextEntries(3))
        }
    }

    @Test fun unknownDecisionSurvivesEncryptedReopenAndLaterCoverage() {
        val mark = BackupResponse("12:3", "00000000/000000FF", null, false)
        open {
            uploadServerDao().insert(server)
            runInTransaction {
                val holds = BackupHolds(this, server)
                holds.observe(mark, upload = true)
                holds.save(BackupRow("USAGE:1", "USAGE:1", 0, listOf(USAGE_EVENTS)), "2026-01-01T00:00:10Z", byteArrayOf(1), 1, 2, mark)
            }
            holdUnknownDecision(server, 1, 2)
        }
        open {
            assertTrue(decisionHeld(server, 1, 2))
            assertFalse(decisionHeld(server, 1, 3))
            assertFalse(decisionHeld(server.copy(createdAt = "other"), 1, 2))
            runInTransaction {
                val holds = BackupHolds(this, server)
                holds.observe(mark.copy(boundary = "00000000/00000100"), upload = false)
                holds.settle()
                assertEquals(0, releasePage(pressure = true))
                assertEquals(1, number("SELECT count(*) FROM backup_payload WHERE payload=X'01'"))
                assertEquals(1, number("SELECT count(*) FROM backup_copy"))
            }
        }
    }

    @Test fun restoredTimelineAndDelayedReplyKeepTheUncoveredBytesAcrossReopens() {
        val mark = BackupResponse("12:3", "00000000/000000FF", null, false)
        open {
            runInTransaction {
                val holds = BackupHolds(this, server)
                holds.observe(mark, upload = true)
                holds.save(BackupRow("USAGE:1", "USAGE:1", 0, listOf(USAGE_EVENTS)), "2026-01-01T00:00:10Z", byteArrayOf(1), 1, 2, mark)
            }
        }
        open {
            runInTransaction {
                val holds = BackupHolds(this, server)
                holds.observe(BackupResponse("12:4", null, null, true), upload = false)
                holds.settle()
            }
        }
        open {
            runInTransaction {
                val holds = BackupHolds(this, server)
                assertFalse(holds.observe(mark.copy(boundary = "00000000/00000100"), upload = false))
                holds.settle()
                assertEquals(0, releasePage(pressure = true))
                assertEquals(1, number("SELECT count(*) FROM backup_payload WHERE payload=X'01'"))
                assertEquals(0, number("SELECT count(*) FROM release_count"))
            }
        }
    }

    @Test fun encryptedVersionNineUpgradesWithoutInventingMissingReplayEvidence() {
        System.loadLibrary("sqlcipher")
        val key = UUID.randomUUID().toString().toByteArray()
        val schema = context.assets.open("com.openlattice.chronicle.storage.ChronicleDb/9.json").bufferedReader()
            .use { JSONObject(it.readText()).getJSONObject("database") }
        val factory = SupportOpenHelperFactory(key.copyOf())
        val callback = object : SupportSQLiteOpenHelper.Callback(9) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                val entities = schema.getJSONArray("entities")
                repeat(entities.length()) { i ->
                    val entity = entities.getJSONObject(i)
                    fun create(definition: JSONObject) = db.execSQL(definition.getString("createSql")
                        .replace("\${TABLE_NAME}", entity.getString("tableName")))
                    create(entity)
                    entity.optJSONArray("indices")?.let { indices ->
                        repeat(indices.length()) { create(indices.getJSONObject(it)) }
                    }
                }
                val setup = schema.getJSONArray("setupQueries")
                repeat(setup.length()) { db.execSQL(setup.getString(it)) }
                db.execSQL("INSERT INTO backup_payload VALUES('USAGE:old',',android_usage_events,',28,1,0,'t',5,4,X'0102')")
                db.execSQL("INSERT INTO backup_copy VALUES('USAGE:old','one',1,'1:2','00000000/00000001')")
            }
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("fixture")
        }
        factory.create(SupportSQLiteOpenHelper.Configuration.builder(context).name(name).callback(callback).build()).use {
            assertEquals(9, it.writableDatabase.version)
        }
        repeat(2) {
            val db = ChronicleDb.buildRoomInstance(context, SupportOpenHelperFactory(key.copyOf()), name)
            try {
                assertEquals(ChronicleDb.VERSION, db.openHelper.writableDatabase.version)
                assertEquals(1, db.number("""SELECT count(*) FROM backup_payload JOIN backup_copy c USING(item)
                    WHERE payload=X'0102' AND accepted='00000000/00000001' AND c.queueKey IS NULL
                    AND c.queuedByServerMillis IS NULL AND c.captureClockEpoch IS NULL"""))
            } finally { db.close() }
        }
    }

    private fun burstApi(words: List<Int>, sent: MutableList<ByteArray>): RestrictedChronicleStudyApi {
        // Capture Retrofit's request before any DNS or socket access. No server or credential is involved.
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val bytes = Buffer().also { checkNotNull(request.body).writeTo(it) }.readByteArray()
            val burst = SensorUpload.parseFrom(bytes).burstsList.single()
            assertEquals(words, burst.valuesList)
            sent += bytes
            val item = """{"source":"android_sensor_accelerometer","captureSeq":${burst.captureSeq},"trimmed":0}"""
            val reply = """{"accepted":[$item],"discarded":[],"settingsVersion":3}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(reply.toResponseBody()).build()
        }.build()
        return Retrofit.Builder().baseUrl("https://example.invalid/").client(client)
            .addConverterFactory(MoshiConverterFactory.create(ChronicleJson.moshi))
            .addCallAdapterFactory(ChronicleCallAdapterFactory()).build().create(RestrictedChronicleStudyApi::class.java)
    }

    private fun syntheticAxes(): List<List<Float>> {
        // Positive and negative zero-sensitive and non-finite words must survive without JSON rounding.
        val special = listOf(0x80000000, 0x7fc00001, 0x7fc01234, 0xffc05678, 0x7f800000,
            0xff800000, 0x00000001, 0x80000001, 0x15ae43fd, 0x95ae43fd).map { it.toInt() }
        return (0..500).map { index ->
            listOf(Float.fromBits(special.getOrNull(index) ?: (0x3f800000 + index)),
                Float.fromBits(index + 1), Float.fromBits(0xbf800000.toInt() + index))
        }
    }

    private fun syntheticReadings(axes: List<List<Float>>, start: OffsetDateTime, export: Boolean): List<SensorSampleEntry> {
        fun hex(value: Float) = value.toRawBits().toUInt().toString(16).padStart(8, '0')
        if (export) {
            check(context.packageName == "com.bcm.chronicle.queueproof1213")
            File(context.filesDir, "words-oracle.tsv").writeText(axes.joinToString("\n", postfix = "\n") { row ->
                row.joinToString("\t") { hex(it) }
            })
        }
        return axes.mapIndexed { index, values ->
            SensorSampleEntry(UUID.randomUUID().toString(), "accelerometer",
                start.plusNanos(index * 10_000_000L).toString(), "UTC", values[0], values[1], values[2], null,
                3, values.joinToString(prefix = "[", postfix = "]") {
                    if (it.isFinite()) it.toString() else "bits:" + hex(it)
                })
        }
    }

    @Test fun encryptedBurstSpansPagesAfterAPolicyHoldAndPreservesEveryFloatWord() {
        val start = OffsetDateTime.parse("2026-09-24T10:00:00.001Z")
        val light = SensorSampleEntry(UUID.randomUUID().toString(), "light", start.minusNanos(1).toString(),
            "UTC", 2f, null, null, null, 1, "[2.0]")
        val axes = syntheticAxes()
        val export = InstrumentationRegistry.getArguments().getString("exportSyntheticWords") == "true"
        val readings = syntheticReadings(axes, start, export)
        val words = (0..2).flatMap { axis -> axes.map { it[axis].toRawBits() } }
        val accepted = BackupResponse("12:3", "00000000/000000FF", null, false, protobuf = true)
        val sent = mutableListOf<ByteArray>()
        val api = burstApi(words, sent)
        val study = UUID.randomUUID()
        fun ChronicleDb.encode(rows: List<SensorSampleEntry>, label: String? = null): ByteArray {
            val encoder = SensorBursts(this)
            val body = encoder.encode(rows.map { it.toAndroidSensorSample(true) })
            if (label == null) return Buffer().also { body.writeTo(it) }.readByteArray()
            val receipt = encoder.receipt(api.uploadSensorBursts(study, server.participantId, mapOf(
                CollectionUploadEvidence.SETTINGS_VERSION_HEADER to "3",
                CollectionUploadEvidence.DECISION_SEQ_HEADER to "4"), body))
            assertEquals(rows.size, receipt.acceptedIds.size)
            val bytes = sent.last()
            if (export) File(context.filesDir, "words-$label.pb").writeBytes(bytes)
            return bytes
        }
        lateinit var original: ByteArray
        open {
            uploadServerDao().insert(server)
            // Both were delivered. Only the simulated distribution rule should hold the light sample.
            recordDecisionDelivery(server, 2, 3)
            recordDecisionDelivery(server, 3, 4)
            sensorSampleDao().insertAll(listOf(light) + readings)
            original = encode(readings, "original")
        }
        open {
            val rows = sensorSampleDao().getByIds(readings.map { it.id }).associateBy { it.id }
            val captured = readings.map { rows.getValue(it.id) }
            assertArrayEquals(original, encode(captured))
            runInTransaction {
                val holds = BackupHolds(this, server)
                holds.observe(accepted, true)
                for (row in listOf(light) + captured) {
                    val key = "SENSOR:${row.id}"
                    val module = if (row == light) SENSOR_LIGHT else SENSOR_ACCELEROMETER
                    holds.save(BackupRow(key, key, 0, listOf(module)), row.timestamp, serializeMalformedRow(row),
                        if (row == light) 2 else 3, if (row == light) 3 else 4, accepted)
                }
                sensorSampleDao().deleteByIds(listOf(light.id) + captured.map { it.id })
                holds.observe(accepted.copy(lineage = "12:4", accepted = null), false)
                holds.settle()
            }
        }
        open {
            assertEquals(0, sensorSampleDao().count())
            val windows = QueueCaptureWindows(emptyList(), Long.MIN_VALUE, 0, emptyList())
            val held = mutableListOf<String>()
            // The Open test build allows both sensors. Simulate a distribution holding light only.
            val replay = replayPage(server, UploadQueueTable.SENSOR, windows, 500) { copy ->
                val row = copy.row as SensorSampleEntry
                if (row.sensorType == "light") held += row.id
                row.sensorType != "light"
            }
            assertEquals(listOf(light.id), held)
            assertEquals(readings.map { it.id }, replay.map { it.evidence.rowId })
            assertTrue(replay.all { it.burstSize == 501 && it.evidence.settingsVersion == 3 })
            assertArrayEquals(original, encode(replay.map { it.row as SensorSampleEntry }, "replay"))
            assertEquals(2, sent.size)
            runInTransaction { assertEquals(0, releasePage(true)) }
            assertEquals(502, number("SELECT count(*) FROM backup_copy WHERE lineage='12:3'"))
        }
    }

    @Test fun receiptPrecedesLater503AcrossEncryptedReopen() {
        // The production upload path reads the target app’s clock and enrollment preferences.
        assumeTrue("Requires the isolated queue fixture", context.packageName == "com.bcm.chronicle.queueproof1213")
        val owner = server.copy(studyId = UUID.randomUUID().toString(), apiKey = "test-only")
        val calls = mutableListOf<String>()
        val proof = "v1." + "A".repeat(3 * 1024 * 1024)
        // The terminal interceptor never opens a socket.
        val client = OkHttpClient.Builder().addInterceptor(BackupResponse.interceptor).addInterceptor { chain ->
            val request = chain.request()
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("synthetic")
            if (request.header("X-Chronicle-Decision-Receipt") == "restore-v1") {
                calls.add("restore")
                check(request.url.encodedPath.endsWith("/android/collection-ack"))
                check(request.header("X-Api-Key") == owner.apiKey)
                check(request.header("X-Chronicle-Random-Device-Id") == owner.sourceRandomDeviceId)
                val body = JSONObject(Buffer().also { checkNotNull(request.body).writeTo(it) }.readUtf8())
                check(body.getInt("settingsVersion") == 5 && body.getLong("decisionSeq") == 2L)
                check(body.getString("receipt") == proof)
                val reply = """{"msg":"Restored collection acknowledgment ${UUID.randomUUID()}", "settingsVersion":5,"decisionSeq":2}"""
                response.code(200).body(reply.toResponseBody()).build()
            } else {
                val seq = checkNotNull(request.header(CollectionUploadEvidence.DECISION_SEQ_HEADER))
                calls.add(seq)
                val unknown = """{"status":400,"type":"${UploadLimits.DECISION_UNKNOWN_TYPE}"}"""
                if (seq == "2") response.code(400).body(unknown.toResponseBody()).build()
                else response.code(503).body("{}".toResponseBody()).build()
            }
        }.build()
        val api = Retrofit.Builder().baseUrl("https://example.invalid/").client(client)
            .addConverterFactory(MoshiConverterFactory.create(ChronicleJson.moshi))
            .addCallAdapterFactory(ChronicleCallAdapterFactory()).build().create(ChronicleStudyApi::class.java)
        fun ChronicleDb.upload() = UploadExecutor(context, this) { api }.uploadForServer(owner, { false }) { }
        open {
            uploadServerDao().insert(owner)
            for (seq in 2L..3L) {
                recordDecisionDelivery(owner, 5, seq, if (seq == 2L) proof else null)
                val sample = ExtractedUsageEvent(eventType = fromInteractionType("Activity Resumed"),
                    appPackageName = "example.invalid", interactionType = "Activity Resumed",
                    timestamp = OffsetDateTime.parse("2026-09-24T10:00:00Z").plusSeconds(seq), timezone = "UTC",
                    user = "fixture", applicationLabel = "fixture", clientEventId = UUID.randomUUID(),
                    usageIdentityVersion = 2, uncertainReread = false)
                val row = QueueEntry(1000L + seq, seq, JsonSerializer.serializeQueueEntry(listOf(sample)))
                queueEntryData().insertEntry(row)
                uploadQueueEvidenceDao().put(listOf(UploadQueueEvidence("USAGE", row.queueKey, 5, seq, 1234, 1000, 1001, "original")))
            }
            assertEquals(1, upload())
            assertEquals(listOf("2", "3"), calls)
            assertTrue(decisionHeld(owner, 5, 2))
        }
        open {
            assertEquals(1, upload())
            assertEquals(listOf("2", "3", "restore", "3"), calls)
            assertTrue(decisionHeld(owner, 5, 2))
            assertEquals(2, queueEntryData().getSize())
        }
        open {
            assertEquals(1, upload())
            assertEquals(listOf("2", "3", "restore", "3", "restore", "3"), calls)
            assertTrue(decisionHeld(owner, 5, 2))
            assertEquals(2, queueEntryData().getSize())
        }
    }

    private fun usageApi(id: UUID, bodies: MutableList<String>): ChronicleStudyApi {
        // The terminal interceptor synthesizes the response without proceeding to any network transport.
        val client = OkHttpClient.Builder().addInterceptor(BackupResponse.interceptor).addInterceptor { chain ->
            val request = chain.request()
            assertEquals("5", request.header(CollectionUploadEvidence.SETTINGS_VERSION_HEADER))
            assertEquals("7", request.header(CollectionUploadEvidence.DECISION_SEQ_HEADER))
            bodies += Buffer().also { checkNotNull(request.body).writeTo(it) }.readUtf8()
            val receipt = """{"acceptedIds":["$id"],"discardedIds":[],"settingsVersion":5}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("X-Chronicle-System-ID", "12")
                .header("X-Chronicle-Timeline", if (bodies.size == 1) "3" else "4")
                .apply { if (bodies.size != 2) header("X-Chronicle-Accepted-LSN", "0/FF") }
                .body(receipt.toResponseBody()).build()
        }.build()
        return Retrofit.Builder().baseUrl("https://example.invalid/").client(client)
            .addConverterFactory(MoshiConverterFactory.create(ChronicleJson.moshi))
            .addCallAdapterFactory(ChronicleCallAdapterFactory()).build().create(ChronicleStudyApi::class.java)
    }

    @Test fun encryptedReplayKeepsTheOriginalCaptureAndWaitsForEveryDestination() {
        val owner = server.copy(studyId = UUID.randomUUID().toString())
        val id = UUID.randomUUID()
        val sample = ExtractedUsageEvent(eventType = fromInteractionType("Activity Resumed"),
            appPackageName = "example.invalid", interactionType = "Activity Resumed",
            timestamp = OffsetDateTime.parse("2026-09-24T10:00:00Z"), timezone = "UTC",
            user = "fixture", applicationLabel = "fixture", clientEventId = id,
            usageIdentityVersion = 2, uncertainReread = false)
        val row = QueueEntry(1001L, 1L, JsonSerializer.serializeQueueEntry(listOf(sample)))
        val evidence = UploadQueueEvidence("USAGE", row.queueKey, 5, 7, 1234, 1000, 1001, "original")
        val bodies = mutableListOf<String>()
        val api = usageApi(id, bodies)
        fun ChronicleDb.upload() = UploadExecutor(context, this) { api }.uploadForServer(owner, { false }) { }
        open {
            uploadServerDao().insert(owner)
            recordDecisionDelivery(owner, 5, 7)
            queueEntryData().insertEntry(row)
            uploadQueueEvidenceDao().put(listOf(evidence))
            assertEquals(0, upload())
            assertEquals(0, queueEntryData().getSize())
            runInTransaction {
                openHelper.writableDatabase.execSQL("INSERT INTO backup_copy(item,destination,required) VALUES(?,'other',1)",
                    arrayOf("USAGE:$id"))
                BackupHolds(this, owner).observe(BackupResponse("12:4", null, null, false), false)
            }
        }
        open {
            fun page(epoch: String) = replayPage(owner, UploadQueueTable.USAGE,
                QueueCaptureWindows(listOf(1100L..1200L), Long.MIN_VALUE, 0, emptyList(), captureClockEpoch = epoch), 10)
            assertEquals(evidence, page("original").single().evidence)
            assertTrue(page("reboot").isEmpty())
            assertEquals(1, upload())
            runInTransaction { assertEquals(0, releasePage(true)) }
        }
        open {
            assertEquals(0, upload())
            assertEquals(3, bodies.size)
            assertEquals(1, bodies.distinct().size)
            assertEquals(1, number("SELECT sum(usageEventsUploaded) FROM upload_stats"))
            assertEquals(1, number("SELECT count(*) FROM backup_copy WHERE lineage='12:4'"))
            runInTransaction {
                assertEquals(0, releasePage(true))
                BackupHolds(this, owner).apply {
                    observe(BackupResponse("12:4", null, "00000000/00000100", false), false)
                    settle()
                }
            }
        }
        open {
            assertEquals(1, number("SELECT count(*) FROM backup_copy WHERE destination='other' AND accepted IS NULL"))
            assertEquals(1, number("SELECT count(*) FROM backup_payload"))
            assertEquals(0, number("SELECT count(*) FROM release_count"))
            assertEquals(0, upload())
            assertEquals(3, bodies.size)
        }
    }
}
