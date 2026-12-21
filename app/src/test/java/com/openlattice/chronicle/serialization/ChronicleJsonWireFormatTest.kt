package com.openlattice.chronicle.serialization

import org.junit.Assert.assertThrows

import com.openlattice.chronicle.data.ParticipationStatus

import com.openlattice.chronicle.api.EnrollmentResponse
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.AndroidUploadDiagnosticEvent
import com.openlattice.chronicle.collection.AndroidCollectionAcknowledgment
import com.openlattice.chronicle.collection.BatteryChargingState
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.HealthConnectRecordType
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidFlavour
import com.squareup.moshi.JsonDataException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import com.openlattice.chronicle.collection.CollectionSettings

/**
 * The server decodes these enums through Jackson @JsonValue ids. v49 swapped the Retrofit
 * converter to Moshi, whose default enum adapter emits constant names instead — every
 * collection-ack POST 400'd and the consent trail was never recorded. These tests pin the
 * wire format at the Moshi boundary so a converter or adapter change cannot regress it again.
 */
class ChronicleJsonWireFormatTest {
    @Test
    fun unknownParticipationStatusFailsClosedWithoutLosingErasureSignal() {
        val adapter = ChronicleJson.adapter<ParticipationStatus>(ParticipationStatus::class.java)
        assertEquals(ParticipationStatus.UNKNOWN, adapter.fromJson("\"UNRECOGNIZED_STATUS\""))
        for (status in ParticipationStatus.values()) {
            assertEquals(status, adapter.fromJson("\"${status.name}\""))
        }
    }


    private val ackAdapter = ChronicleJson.wire.adapter(AndroidCollectionAcknowledgment::class.java)
    private val moduleIdAdapter = ChronicleJson.moshi.adapter(AndroidCollectionSource::class.java)
    private val batteryStateAdapter = ChronicleJson.moshi.adapter(BatteryChargingState::class.java)

    @Test
    fun collectionAckSerializesSourceIdsAndTheFlavour() {
        val json = ackAdapter.toJson(
            AndroidCollectionAcknowledgment(
                flavour = AndroidFlavour.research,
                acknowledgedSources = setOf(AndroidCollectionSource.USAGE_EVENTS, AndroidCollectionSource.SENSOR_ACCELEROMETER),
                declinedSources = setOf(AndroidCollectionSource.BATTERY),
                unavailableSources = setOf(AndroidCollectionSource.SENSOR_GYROSCOPE),
                acknowledgedAt = OffsetDateTime.parse("2026-07-15T00:00:00Z"),
                settingsVersion = 4,
                decisionSeq = 2,
            )
        )

        assertEquals(
            """{"flavour":"research","acknowledgedSources":["android_usage_events","android_sensor_accelerometer"],""" +
                """"acknowledgedAt":"2026-07-15T00:00:00Z","declinedSources":["android_battery"],""" +
                """"unavailableSources":["android_sensor_gyroscope"],"trigger":"ENROLLMENT","settingsVersion":4,""" +
                """"decisionSeq":2}""",
            json,
        )
    }

    @Test
    fun wireSecondsPreserveStoredDatesAndNanoseconds() {
        val wire = ChronicleJson.wire.adapter(OffsetDateTime::class.java)
        val midnight = OffsetDateTime.parse("2026-07-15T00:00:00Z")
        assertEquals("\"2026-07-15T00:00:00Z\"", wire.toJson(midnight))
        assertEquals("\"2026-07-15T00:00Z\"", ChronicleJson.moshi.adapter(OffsetDateTime::class.java).toJson(midnight))
        val precise = OffsetDateTime.parse("2026-07-15T00:00:00.123456789+05:45")
        assertEquals(precise, wire.fromJson(wire.toJson(precise)))
    }

    @Test
    fun uploadDiagnosticDaySerializesAsIsoDate() {
        val adapter = ChronicleJson.moshi.adapter(AndroidUploadDiagnosticEvent::class.java)
        val event = AndroidUploadDiagnosticEvent(
            id = "7b0d4c52-3f3e-4a8e-9a55-2f5f2a0e6c11",
            day = LocalDate.parse("2026-09-30"),
            moduleFamily = "USAGE_LIFECYCLE",
            issueCode = "TIMEOUT",
            count = 1,
            firstOccurredAt = OffsetDateTime.parse("2026-09-30T12:00:00Z"),
            lastOccurredAt = OffsetDateTime.parse("2026-09-30T12:00:00Z"),
        )

        val json = adapter.toJson(event)

        assertTrue(json, json.contains("\"day\":\"2026-09-30\""))
        assertEquals(event, adapter.fromJson(json))
    }

    @Test
    fun protocolEnumsAcceptOnlyCurrentWireIds() {
        assertEquals(AndroidCollectionSource.USAGE_EVENTS, moduleIdAdapter.fromJson("\"android_usage_events\""))
        assertThrows(JsonDataException::class.java) { moduleIdAdapter.fromJson("\"USAGE_EVENTS\"") }
        // The pre-source ids are not wire ids any more.
        assertThrows(JsonDataException::class.java) { moduleIdAdapter.fromJson("\"usage_events\"") }
        assertThrows(JsonDataException::class.java) {
            ChronicleJson.adapter<HealthConnectRecordType>(HealthConnectRecordType::class.java).fromJson("\"STEPS\"")
        }
    }

    @Test
    fun moduleIdRejectsUnknownId() {
        assertThrows(JsonDataException::class.java) {
            moduleIdAdapter.fromJson("\"not_a_module\"")
        }
    }

    @Test
    fun retiredModuleSettingFieldsFromAnOlderServerAreIgnored() {
        val setting = ChronicleJson.moshi.adapter(AndroidSourceSetting::class.java).fromJson(
            """{"enabled":false,"disableDisposition":"discard_and_stop","uploadCadence":{"intervalSeconds":60},""" +
                """"batteryPolicy":{"minLevelPercent":30},"networkPolicy":{"requireUnmetered":true}}""",
        )
        assertEquals(AndroidSourceSetting(enabled = false), setting)
    }

    @Test
    fun ordinaryWireEnumsUseStableNamesWithoutReflectiveFieldLookup() {
        assertEquals("\"UNKNOWN\"", batteryStateAdapter.toJson(BatteryChargingState.UNKNOWN))
        assertEquals(BatteryChargingState.CHARGING, batteryStateAdapter.fromJson("\"CHARGING\""))
    }

    @Test
    fun ordinaryWireEnumRejectsUnknownName() {
        assertThrows(JsonDataException::class.java) {
            batteryStateAdapter.fromJson("\"RENAMED_BY_MINIFIER\"")
        }
    }

    private val settingsAdapter = ChronicleJson.moshi.adapter(AndroidCollectionSettings::class.java)

    /**
     * The android projection as `GET .../settings/collection/android` serves it. A source id this build does not know
     * (a newer server's source, or an iOS id) and a field it does not know are skipped.
     */
    @Test
    fun androidProjectionSkipsUnknownAndForeignSourceIds() {
        val settings = settingsAdapter.fromJson(
            """{"platform":"android","version":3,"settingsVersion":4,"newerTopLevelField":true,"sources":{""" +
                """"android_future_source":{"enabled":true},"ios_battery":{"enabled":true},""" +
                """"usage_events":{"enabled":true},""" +
                """"android_usage_events":{"enabled":true,"futureField":1}}}""",
        )!!
        assertEquals(mapOf(AndroidCollectionSource.USAGE_EVENTS to AndroidSourceSetting(enabled = true)), settings.sources)
        assertEquals(CollectionSettings.CURRENT_VERSION, settings.version)
        assertEquals(4, settings.settingsVersion)
        assertEquals(settings, settingsAdapter.fromJson(settingsAdapter.toJson(settings)))
    }

    /**
     * The study's Original Chronicle switch and silence form length (contract section 3): absent means off and no form;
     * both round-trip; a length outside 1 to 2160 hours fails the fetch.
     */
    @Test
    fun androidProjectionCarriesOriginalChronicleAndTheSilenceFormLength() {
        val base = """{"platform":"android","version":3,"settingsVersion":4,"sources":{}"""
        val absent = settingsAdapter.fromJson("$base}")!!
        assertEquals(false, absent.originalChronicle)
        assertEquals(null, absent.silentAfterHours)
        val set = settingsAdapter.fromJson("$base,\"originalChronicle\":true,\"silentAfterHours\":48}")!!
        assertEquals(true, set.originalChronicle)
        assertEquals(48, set.silentAfterHours)
        assertEquals(set, settingsAdapter.fromJson(settingsAdapter.toJson(set)))
        assertEquals(absent, settingsAdapter.fromJson(settingsAdapter.toJson(absent)))
        assertEquals(null, settingsAdapter.fromJson("$base,\"silentAfterHours\":null}")!!.silentAfterHours)
        for (bad in listOf(0, 2161)) {
            assertTrue(runCatching { settingsAdapter.fromJson("$base,\"silentAfterHours\":$bad}") }.exceptionOrNull() is JsonDataException)
        }
    }

    /** Only version 3 of the android projection is read; any other shape fails the fetch instead of guessing. */
    @Test
    fun androidProjectionRejectsOtherVersionsPlatformsAndShapes() {
        val rejected = listOf(
            // the version-2 AndroidDataCollectionSetting shape
            """{"modules":{"usage_events":{"enabled":true}},"version":2,"settingsVersion":4}""",
            """{"platform":"android","version":2,"settingsVersion":4,"sources":{}}""",
            """{"platform":"android","settingsVersion":4,"sources":{}}""",
            """{"platform":"ios","version":3,"settingsVersion":4,"sources":{}}""",
            """{"version":3,"settingsVersion":4,"sources":{}}""",
            """{"platform":"android","version":3,"sources":{}}""",
            """{"platform":"android","version":3,"settingsVersion":0,"sources":{}}""",
            """{"platform":"android","version":3,"settingsVersion":4}""",
        )
        rejected.forEach { json ->
            assertThrows(json, JsonDataException::class.java) { settingsAdapter.fromJson(json) }
        }
    }

    /** An enrollment answer without a hard-stop generation decodes with none; a negative one is refused. */
    @Test
    fun anEnrollmentAnswerWithoutAHardStopGenerationHasNone() {
        val adapter = ChronicleJson.moshi.adapter(EnrollmentResponse::class.java)
        val id = UUID.randomUUID()
        assertEquals(EnrollmentResponse(id, apiKey = "ck_key"),
            adapter.fromJson("""{"chronicleId":"$id","apiKey":"ck_key","hardStopGeneration":null}"""))
        assertThrows(IllegalArgumentException::class.java) {
            adapter.fromJson("""{"chronicleId":"$id","apiKey":"ck_key","hardStopGeneration":-1}""")
        }
    }
}
