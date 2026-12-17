package com.openlattice.chronicle.services.sensors

import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.deserializeMalformedRow
import com.openlattice.chronicle.storage.serializeMalformedRow
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SensorReplayWordsTest {
    private val row = SensorSampleEntry(UUID.randomUUID().toString(), "accelerometer", "2026-09-24T10:00:00Z",
        "UTC", Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NaN, null, 3)

    @Test fun rawValuesRetainNaNPayloadsEvenWhenTheAxisColumnIsCanonicalized() {
        for (nan in listOf("7fc00001", "7fc01234", "ffc05678", "7f800123", "ff800123")) {
            val original = row.copy(valuesJson = "[bits:7f800000, bits:ff800000, bits:$nan]")
            val restored = checkNotNull(deserializeMalformedRow(serializeMalformedRow(original), SensorSampleEntry::class.java))
            assertEquals(original, restored)
            val values = restored.toAndroidSensorSample(true).values
            assertEquals(listOf(0x7f800000, 0xff800000.toInt(), nan.toUInt(16).toInt()), values.map { it.toRawBits() })
        }
    }

    @Test fun invalidQuotedAxesDoNotBecomeReadings() {
        val encoded = serializeMalformedRow(row).decodeToString()
        for (invalid in listOf("1f", "0x1.0p1", "Infinity!", "NaN0", "+Infinity", "1e900", "unknown", "")) {
            val raw = encoded.replace("\"Infinity\"", "\"$invalid\"").encodeToByteArray()
            assertThrows(IllegalArgumentException::class.java) { deserializeMalformedRow(raw, SensorSampleEntry::class.java) }
        }
    }
}
