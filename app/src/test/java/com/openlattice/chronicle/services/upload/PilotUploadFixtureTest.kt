package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.AndroidDeviceSensorAvailability
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.android.ChronicleSample
import com.openlattice.chronicle.android.UploadReceipt
import com.openlattice.chronicle.android.fromInteractionType
import com.openlattice.chronicle.api.ChronicleStudyApi
import com.openlattice.chronicle.api.CollectedUploadHeaders
import com.openlattice.chronicle.collection.BatterySample
import com.openlattice.chronicle.collection.battery.toBatterySample
import com.openlattice.chronicle.collection.usage.UsageClockFrame
import com.openlattice.chronicle.collection.usage.UsagePollOutcome
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.ChronicleCallAdapterFactory
import com.openlattice.chronicle.serialization.ChronicleJson
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.services.usage.UsageIdentityPoll
import com.openlattice.chronicle.services.usage.UsageIdentityState
import com.openlattice.chronicle.services.usage.buildUsageQueueEntries
import com.openlattice.chronicle.storage.BatterySampleEntry
import java.io.File
import java.time.OffsetDateTime
import java.util.UUID
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

/**
 * Phone half: small, distinct pilot rows go through the production mappers, encoder and Retrofit, and
 * every collected value is in the bytes on the wire under the name the backend reads; the backend's receipt for them
 * decodes back to their IDs. With CHRONICLE_ANDROID_PILOT_UPLOAD_DIR set, each body is written there as
 * `<last path segment>.json` (usage posts to `.../android`) for the backend half to ingest and export.
 */
class PilotUploadFixtureTest {
    private val study = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val participant = "pilot-p-07"
    private val sent = linkedMapOf<String, ByteArray>()
    private var reply = ""

    private val api = Retrofit.Builder().baseUrl("https://example.invalid/").client(OkHttpClient.Builder().addInterceptor { chain ->
        sent[chain.request().url.encodedPath.substringAfterLast('/')] = uploadedBodyBytes(chain.request().body)
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(reply.toResponseBody()).build()
    }.build()).addConverterFactory(MoshiConverterFactory.create(ChronicleJson.moshi).withNullSerialization())
        .addCallAdapterFactory(ChronicleCallAdapterFactory()).build().create(ChronicleStudyApi::class.java)
    private val headers = CollectedUploadHeaders(randomDeviceId = "device-7", apiKey = "ck_key").toMap()

    /** The JSON tree, read without the Android row classes. */
    private fun json(bytes: ByteArray): Any? = ChronicleJson.moshi.adapter(Any::class.java).fromJson(bytes.decodeToString())
    private fun tree(bytes: ByteArray): List<Map<*, *>> = (json(bytes) as List<*>).map { it as Map<*, *> }
    private operator fun Map<*, *>.get(name: String): Any? = entries.firstOrNull { it.key == name }?.value

    @Test fun usageZoneEvidenceSurvivesQueueSerializationAndTheActualWireEncoder() {
        val provenance = listOf("observed_change_log", "reported_at_read", null)
        val events = provenance.map { value ->
            ExtractedUsageEvent("org.example.zone", "Activity Resumed", 1,
                OffsetDateTime.parse("2026-01-15T11:00:00+01:00"), "Europe/Berlin", "", "Example",
                clientEventId = UUID.randomUUID(), usageIdentityVersion = 2, uncertainReread = false, timezoneProvenance = value)
        }
        val queue = JsonSerializer.deserializeQueueEntry(JsonSerializer.serializeQueueEntry(events))
        val wire = mapUsageSamplesForUpload(queue)
        val body = checkNotNull(CollectedUploadBody.encode(wire, ChronicleSample::class.java))
        val rows = tree(uploadedBodyBytes(body))
        assertEquals(provenance, rows.map { it["timezoneProvenance"] })
        assertEquals(List(3) { 3600 }, rows.map { OffsetDateTime.parse(it["timestamp"] as String).offset.totalSeconds })
    }

    // Historical replay scripts select this method by name. Feed it queued labels and activity classes
    // to verify neither field leaks into App Usage after Shared Device Use and In-App Sections were separated.
    @Test fun usageRowsCarryLabelsActivityClassZoneAndTheirIds() {
        val ids = (1..4).map { UUID.fromString("00000000-0000-0000-0000-0000000000a$it") }
        val queued = listOf(
            ExtractedUsageEvent("cl.banco.app", "Activity Resumed", fromInteractionType("Activity Resumed"),
                OffsetDateTime.parse("2026-10-30T09:15:00-03:00"), "America/Santiago", "Study participant", "Banco",
                "cl.banco.app.Login", ids[0], 2, false),
            ExtractedUsageEvent("com.whatsapp", "Activity Paused", fromInteractionType("Activity Paused"),
                OffsetDateTime.parse("2026-10-30T21:40:00-03:00"), "America/Santiago", "Someone else", "WhatsApp",
                null, ids[1], 2, false),
            ExtractedUsageEvent("cl.banco.app", "Activity Paused", fromInteractionType("Activity Paused"),
                OffsetDateTime.parse("2026-10-30T09:17:00-03:00"), "America/Santiago", "Study participant", "Banco",
                "cl.banco.app.Login", ids[2], 2, false),
            // Opened two minutes before the pause above, creating a second app session in the replay.
            ExtractedUsageEvent("com.whatsapp", "Activity Resumed", fromInteractionType("Activity Resumed"),
                OffsetDateTime.parse("2026-10-30T21:38:00-03:00"), "America/Santiago", "Someone else", "WhatsApp",
                null, ids[3], 2, false),
        )
        reply = """{"acceptedIds":[${ids.joinToString(",") { "\"$it\"" }}],"discardedIds":[],"settingsVersion":4}"""
        val rows = mapUsageSamplesForUpload(queued)
        val receipt = api.uploadAndroidUsageEventData(study, participant, headers,
            checkNotNull(CollectedUploadBody.encode(rows, ChronicleSample::class.java)))

        val wire = tree(sent.getValue("android"))
        assertEquals(listOf("cl.banco.app", "com.whatsapp", "cl.banco.app", "com.whatsapp"), wire.map { it["appPackageName"] })
        // The answer and the section name are Shared Device Use's and In-App Sections' own rows (contract 19 Dec).
        wire.forEach {
            assertFalse("$it", it.containsKey("user"))
            assertFalse("$it", it.containsKey("activityClass"))
        }
        assertEquals(List(4) { null }, wire.map { it["serviceClass"] })
        assertEquals(listOf("Banco", "WhatsApp", "Banco", "WhatsApp"), wire.map { it["applicationLabel"] })
        assertEquals(listOf("Activity Resumed", "Activity Paused", "Activity Paused", "Activity Resumed"),
            wire.map { it["interactionType"] })
        assertEquals(listOf(1.0, 2.0, 2.0, 1.0), wire.map { it["eventType"] })
        assertEquals(List(4) { "America/Santiago" }, wire.map { it["timezone"] })
        assertEquals(listOf("2026-10-30T12:15:00Z", "2026-10-31T00:40:00Z", "2026-10-30T12:17:00Z", "2026-10-31T00:38:00Z"),
            wire.map { OffsetDateTime.parse(it["timestamp"] as String).toInstant().toString() })
        assertEquals(ids.map(UUID::toString), wire.map { it["clientEventId"] })
        assertEquals(List(4) { 2.0 }, wire.map { it["usageIdentityVersion"] })
        assertEquals(List(4) { false }, wire.map { it["uncertainReread"] })
        wire.forEach {
            assertFalse(it.containsKey("studyId"))
            assertFalse(it.containsKey("participantId"))
        }
        assertEquals(UploadReceipt(ids.toSet(), emptySet(), 4), receipt)
        export()
    }

    @Test fun usageOccurrenceReceiptsCrossTheProductionUploadBoundary() {
        val event = ExtractedUsageEvent("cl.banco.app", "Activity Resumed", 1,
            OffsetDateTime.parse("2026-10-30T09:15:00-03:00"), "America/Santiago", "Study participant", "Banco",
            "cl.banco.app.Login")
        val timestamp = event.timestamp.toInstant().toEpochMilli()
        val start = timestamp - 60_000
        val after = timestamp + 60_000
        fun capture(count: Int, state: UsageIdentityState?, from: Long, to: Long, ids: List<UUID>): UsageIdentityPoll {
            val receipts = ids.iterator()
            return UsageIdentityPoll(state, UsageClockFrame(1L, 0L), 3,
                UsagePollOutcome(ChronicleData(List(count) { event }), to, state?.polledThrough ?: start, queriedFrom = from),
                corroboratedCursor = true, newReceipt = receipts::next)
        }
        fun post(device: String, samples: List<ChronicleSample>, expected: List<UUID>, uncertain: List<Boolean>) {
            val queued = buildUsageQueueEntries(samples, 1L) { 1L }
                .flatMap { JsonSerializer.deserializeQueueEntry(it.data) }
            reply = """{"acceptedIds":[${expected.joinToString { "\"$it\"" }}],"discardedIds":[],"settingsVersion":4}"""
            val wire = mapUsageSamplesForUpload(queued)
            assertEquals(expected.toSet(), api.uploadAndroidUsageEventData(study, participant,
                CollectedUploadHeaders("device-$device", "ck_key").toMap(),
                checkNotNull(CollectedUploadBody.encode(wire, ChronicleSample::class.java))).acceptedIds)
            val body = sent.remove("android")!!
            assertEquals(expected.map(UUID::toString), tree(body).map { it["clientEventId"] })
            assertEquals(listOf(2.0, 2.0), tree(body).map { it["usageIdentityVersion"] })
            assertEquals(uncertain, tree(body).map { it["uncertainReread"] })
            sent["android-usage-identity-v2-device-$device"] = body
        }
        val first = UUID.fromString("00000000-0000-4000-8000-0000000000a1")
        val secondA = UUID.fromString("00000000-0000-4000-8000-0000000000a2")
        val secondB = UUID.fromString("00000000-0000-4000-8000-0000000000b2")
        val a = capture(2, null, start, after, listOf(first, secondA))
        post("a", a.assign(List(2) { event }), listOf(first, secondA), listOf(false, false))
        val b = capture(1, null, start, after, listOf(first))
        val bNew = b.assign(listOf(event))
        val bAfter = checkNotNull(b.updatedState())
        val bReread = capture(1, bAfter, timestamp - 1L, after + 1L, listOf(secondB))
        post("b", bNew + bReread.assign(listOf(event)), listOf(first, secondB), listOf(false, true))
        export()
    }

    @Test fun batteryRowsCarryEveryMeasuredValue() {
        val id = "00000000-0000-0000-0000-0000000000b1"
        val entry = BatterySampleEntry(id, "2026-10-30T15:00:00.000Z", "America/Santiago", 37, "DISCHARGING",
            "UNPLUGGED", 291, 3812, "GOOD")
        reply = """{"acceptedIds":["$id"],"discardedIds":[],"settingsVersion":4}"""
        val receipt = api.uploadAndroidBatteryData(study, participant, headers,
            checkNotNull(CollectedUploadBody.encode(listOf(entry.toBatterySample()), BatterySample::class.java)))

        assertEquals(UploadReceipt(setOf(UUID.fromString(id)), emptySet(), 4), receipt)
        val row = tree(sent.getValue("battery")).single()
        assertEquals(mapOf("id" to id, "timezone" to "America/Santiago", "levelPercent" to 37.0,
            "chargingState" to "DISCHARGING", "plugType" to "UNPLUGGED", "temperatureDeciC" to 291.0,
            "voltageMillivolts" to 3812.0, "health" to "GOOD", "producerVersion" to null, "trigger" to "SAMPLE"),
            row.filterKeys { it != "timestamp" })
        assertEquals("2026-10-30T15:00:00Z", OffsetDateTime.parse(row["timestamp"] as String).toInstant().toString())
        export()
    }

    @Test fun sensorAvailabilityCarriesInventoryWithoutOwnerIds() {
        reply = "1"
        api.reportAndroidSensorAvailability(study, participant, headers, checkNotNull(CollectedUploadBody.encodeSnapshot(
            AndroidDeviceSensorAvailability(availableSensors = setOf(AndroidSensorType.accelerometer,
                AndroidSensorType.light)), AndroidDeviceSensorAvailability::class.java)))

        val body = json(sent.values.single()) as Map<*, *>
        assertFalse(body.containsKey("participantId"))
        assertFalse(body.containsKey("randomDeviceId"))
        assertEquals(setOf("accelerometer", "light"), (body["availableSensors"] as List<*>).toSet())
        export()
    }

    private fun export() {
        val dir = System.getenv("CHRONICLE_ANDROID_PILOT_UPLOAD_DIR")?.let(::File) ?: return
        dir.mkdirs()
        sent.forEach { (route, bytes) -> File(dir, "$route.json").writeBytes(bytes) }
    }
}
