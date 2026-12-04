package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import java.io.ByteArrayInputStream
import java.time.OffsetDateTime
import java.util.UUID
import java.util.zip.InflaterInputStream
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Collected uploads go deflated, as the server's mobile filter accepts (`Content-Encoding: deflate`, inflated with
 * java.util.zip.InflaterInputStream, chronicle-server MobileApiSignatureFilter at f31869ab). The JSON the server reads is
 * the body's exact bytes.
 */
class DeflateCollectedUploadsTest {
    private val server = MockWebServer().apply { start() }
    private val client = OkHttpClient.Builder().addInterceptor(DeflateCollectedUploads).build()

    @After fun stop() = server.shutdown()

    private fun post(body: okhttp3.RequestBody) {
        server.enqueue(MockResponse().setResponseCode(200))
        client.newCall(Request.Builder().url(server.url("/chronicle/v4/study/s/participant/p/android/sensors/receipt"))
            .post(body).build()).execute().close()
    }

    @Test fun aCollectedUploadIsSentDeflatedAndInflatesToItsExactJson() {
        val samples = (0 until 200).map {
            AndroidSensorSample(UUID.randomUUID(), AndroidSensorType.gyroscope, OffsetDateTime.parse("2026-12-01T10:00:00Z"),
                "America/Chicago", -0f, 0.25f, -0f, null, 3, listOf(-0f, 0.25f, -0f))
        }
        val body = checkNotNull(CollectedUploadBody.encode(samples, AndroidSensorSample::class.java))
        post(body)

        val received = server.takeRequest()
        assertEquals("deflate", received.getHeader("Content-Encoding"))
        val wire = received.body.readByteArray()
        val inflated = InflaterInputStream(ByteArrayInputStream(wire)).use { it.readBytes() }
        assertArrayEquals(body.json().toByteArray(Charsets.UTF_8), inflated)
        assertTrue("negative zero travels as written", "-0.0" in body.json())
        assertTrue("compressed ${wire.size} of ${inflated.size}", wire.size * 4 < inflated.size)
    }

    @Test fun otherRequestBodiesAreSentAsTheyAre() {
        post("""{"enrollmentCode":"x"}""".toRequestBody("application/json".toMediaType()))
        val received = server.takeRequest()
        assertNull(received.getHeader("Content-Encoding"))
        assertEquals("""{"enrollmentCode":"x"}""", received.body.readUtf8())
    }
}
