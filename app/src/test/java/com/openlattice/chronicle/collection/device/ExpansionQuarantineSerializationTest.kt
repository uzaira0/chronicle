package com.openlattice.chronicle.collection.device

import com.openlattice.chronicle.collection.AndroidDeviceSettingsEvent
import com.openlattice.chronicle.storage.UploadQueueTable
import com.openlattice.chronicle.services.upload.DedicatedRowReceipt
import com.openlattice.chronicle.services.upload.DedicatedUploadBatch
import com.openlattice.chronicle.services.upload.DedicatedUploadSource
import com.openlattice.chronicle.services.upload.UsageUploadFixture
import com.openlattice.chronicle.storage.DeviceSettingsSampleEntry
import com.openlattice.chronicle.storage.serializeMalformedRow
import com.openlattice.chronicle.serialization.ChronicleJson
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.openlattice.chronicle.api.ChronicleStudyApi
import com.openlattice.chronicle.utils.Utils
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.MockResponse

class ExpansionQuarantineSerializationTest : UsageUploadFixture() {
    private data class NonFinite(val value: Double, val coordinate: Float, val optional: Double?)

    @Test fun quarantineEncodingPreservesEveryNonFiniteValueAsAString() {
        val raw = serializeMalformedRow(NonFinite(Double.POSITIVE_INFINITY, Float.NaN, Double.NEGATIVE_INFINITY)).toString(Charsets.UTF_8)
        assertTrue(raw.contains("\"value\":\"Infinity\""))
        assertTrue(raw.contains("\"coordinate\":\"NaN\""))
        assertTrue(raw.contains("\"optional\":\"-Infinity\""))
    }

    @Test fun onlyAnExactDedicatedReceiptSettlesTheSubmittedRows() {
        val adapter = ChronicleJson.wire.adapter(DedicatedRowReceipt::class.java)
        fun verify(json: String) = checkNotNull(adapter.fromJson(json)).validate(listOf("01", "2"), 1)
        verify("""{"acceptedIds":["2","01"],"settingsVersion":1}""")
        for (reply in listOf("2", "null", """{"acceptedIds":["01"],"settingsVersion":1}""",
            """{"acceptedIds":["01","2","2"],"settingsVersion":1}""",
            """{"acceptedIds":["01","other"],"settingsVersion":1}""",
            """{"acceptedIds":["01",2],"settingsVersion":1}""",
            """{"acceptedIds":["01","2"],"settingsVersion":2}""",
            """{"acceptedIds":["01","2"],"settingsVersion":1,"discardedIds":["2"]}""")) {
            assertThrows(Exception::class.java) { verify(reply) }
        }
    }

    private fun marked(receipt: String) = MockResponse().setBody(receipt)
        .setHeader("X-Chronicle-System-ID", "17").setHeader("X-Chronicle-Timeline", "2")
        .setHeader("X-Chronicle-Accepted-LSN", "1/FF").setHeader("X-Chronicle-Phone-Hold", "covered")

    private fun batch(mock: MockWebServer): DedicatedUploadBatch<DeviceSettingsSampleEntry, AndroidDeviceSettingsEvent> {
        val dao = db.deviceSettingsSampleDao()
        val api = Utils.createRetrofitAdapter(mock.url("/").toString()).create(ChronicleStudyApi::class.java)
        val source = DedicatedUploadSource<DeviceSettingsSampleEntry, AndroidDeviceSettingsEvent>(
            table = UploadQueueTable.DEVICE_SETTINGS, elementType = AndroidDeviceSettingsEvent::class.java,
            getOldest = dao::getOldestForUpload, getByIds = dao::getByIds, idOf = { it.id },
            deleteByIds = dao::deleteByIds,
            toDto = { if (it.id == "bad") error("invalid settings sample") else it.toAndroidDeviceSettingsEvent() },
            plainUpload = { study, destination, headers, body ->
                api.uploadAndroidDeviceSettingsData(study, destination.participantId, headers, body)
            },
        )
        return DedicatedUploadBatch(context, db, server, source, DeviceSettingsSampleEntry::class.java)
    }

    @Test fun incompleteReceiptKeepsTheEntireBatchForRetry() {
        val row = DeviceSettingsSampleEntry("01", "2026-09-01T00:00:00Z", "UTC", null, 1f,
            null, null, null, null, null, null, null, null)
        val dao = db.deviceSettingsSampleDao()
        dao.insertAll(listOf(row, row.copy(id = "02")))
        MockWebServer().use { mock ->
            val receipt = """{"acceptedIds":["02","01"],"settingsVersion":1}"""
            mock.enqueue(MockResponse().setBody(receipt))
            mock.enqueue(marked("""{"acceptedIds":["01"],"settingsVersion":1}"""))
            mock.enqueue(marked("2"))
            mock.enqueue(marked(receipt))
            val batch = batch(mock)
            repeat(3) {
                assertEquals(1, batch.execute())
                assertEquals(2, dao.count())
            }
            assertEquals(0, batch.execute())
            assertEquals(0, dao.count())
            assertEquals("1", mock.takeRequest().getHeader("X-Chronicle-Row-Receipt"))
            db.openHelper.writableDatabase.query("SELECT count(*) FROM backup_copy WHERE accepted IS NOT NULL").use {
                assertTrue(it.moveToFirst())
                assertEquals(2, it.getInt(0))
            }
        }
    }

    @Test fun mappingFailurePreservesNonFiniteValuesAndUploadsTheRest() {
        val good = DeviceSettingsSampleEntry("good", "2026-09-01T00:00:00Z", "UTC", null, 1f,
            null, null, null, null, null, null, null, null)
        val bad = good.copy(id = "bad", fontScale = Float.POSITIVE_INFINITY)
        db.deviceSettingsSampleDao().insertAll(listOf(bad, good))
        MockWebServer().use { mock ->
            mock.enqueue(marked("""{"acceptedIds":["good"],"settingsVersion":1}"""))
            assertEquals(0, batch(mock).execute())
            assertEquals(1, mock.requestCount)
        }
        val row = db.localDataQuarantineDao().forSource("device_settings_samples").single()
        assertTrue(row.rawData.toString(Charsets.UTF_8).contains("\"fontScale\":\"Infinity\""))
        assertEquals(0, db.deviceSettingsSampleDao().count())
    }
}
