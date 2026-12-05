package com.openlattice.chronicle

import java.io.IOException

import com.openlattice.chronicle.android.ChronicleData
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.models.ExtractedUsageEvent
import com.openlattice.chronicle.serialization.JsonSerializer
import com.openlattice.chronicle.sources.AndroidDevice
import com.openlattice.chronicle.sources.SourceDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting

class TestChronicleDataSerialization {
    private val event = ExtractedUsageEvent(
        appPackageName = "com.example.app",
        interactionType = "Activity Resumed",
        eventType = 1,
        timestamp = OffsetDateTime.parse("2026-07-09T12:34:56Z"),
        timezone = "UTC",
        user = "0",
        applicationLabel = "Example",
        activityClass = "com.example.MainActivity",
    )

    @Test
    fun chronicleDataPreservesDiscriminatorAndRoundTrips() {
        val json = JsonSerializer.toJson(ChronicleData(listOf(event)))

        assertTrue(json.contains("\"@class\":\"${ExtractedUsageEvent::class.java.name}\""))
        assertEquals(event, JsonSerializer.deserializeQueueEntry(json.toByteArray()).single())
    }

    @Test
    fun queueReadRequiresTheNumericEventType() {
        val json = """[{"@class":"${ExtractedUsageEvent::class.java.name}","appPackageName":"com.example.app","interactionType":"Activity Resumed","timestamp":"2026-07-09T12:34:56Z","timezone":"UTC","user":"0","applicationLabel":"Example"}]"""

        assertThrows(IOException::class.java) {
            JsonSerializer.deserializeQueueEntry(json.toByteArray(StandardCharsets.UTF_8))
        }
    }

    @Test
    fun queueReadRejectsArbitraryClassNames() {
        val json = """[{"@class":"java.net.InetSocketAddress","hostname":"attacker.invalid","port":443}]"""

        assertThrows(IOException::class.java) {
            JsonSerializer.deserializeQueueEntry(json.toByteArray(StandardCharsets.UTF_8))
        }
    }

    @Test
    fun sourceDevicePreservesDiscriminatorAndRoundTrips() {
        val device: SourceDevice = AndroidDevice(
            "device", "model", "codename", "brand", "6.0.1", "23", "product", "random-device-id",
            mapOf("channel" to "research"),
        )

        val json = JsonSerializer.toJson<SourceDevice>(device)
        val restored = JsonSerializer.fromJson<SourceDevice>(json)

        assertTrue(json.contains("\"@class\":\"${AndroidDevice::class.java.name}\""))
        assertEquals(device, restored)
    }

    

    /** A source's options may be null (the source runs its defaults); a field this build does not know is skipped. */
    @Test
    fun androidSettingsAcceptNullOptionsAndSkipUnknownFields() {
        val restored = JsonSerializer.fromJson<AndroidCollectionSettings>(
            """{"platform":"android","version":3,"settingsVersion":2,"futureField":true,""" +
                """"sources":{"android_battery":{"enabled":true,"collectionCadence":null,"sensorPolicy":null}}}""",
        )

        assertEquals(mapOf(AndroidCollectionSource.BATTERY to AndroidSourceSetting(enabled = true)), restored?.sources)
        assertEquals(CollectionSettings.CURRENT_VERSION, restored?.version)
        assertEquals(2, restored?.settingsVersion)
    }


}
