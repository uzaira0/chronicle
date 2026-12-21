package com.openlattice.chronicle.services.upload

import android.app.Application
import com.openlattice.chronicle.api.ChronicleStudyApi
import com.openlattice.chronicle.preferences.getDevice
import com.openlattice.chronicle.serialization.ChronicleCallException
import com.openlattice.chronicle.utils.Utils
import java.io.IOException
import java.io.UncheckedIOException
import java.time.Duration
import java.util.UUID
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.robolectric.shadows.ShadowSystemClock

class RetryAfterTest : UsageUploadFixture() {
    private val outage = """{"status":503,"type":"SERVICE_UNAVAILABLE","retryAfter":5}"""

    @Before fun prepare() {
        RetryAfter.prepare(context.applicationContext as Application)
    }

    private fun MockWebServer.status(path: String): Int {
        val factory = Utils.createRetrofitAdapter(url("/").toString()).callFactory()
        return factory.newCall(Request.Builder().url(url(path)).build()).execute().use { it.code }
    }

    @Test fun enrollmentSignalsTheTypedFiveSecondWaitOnlyWithRetryAfter() {
        MockWebServer().use { mock ->
            val api = Utils.createRetrofitAdapter(mock.url("/").toString()).create(ChronicleStudyApi::class.java)
            fun enroll() = api.enroll(
                UUID.randomUUID(), "participant", "device", getDevice(), "a".repeat(64), "b".repeat(64),
                UUID.randomUUID().toString(), "ck_AAAAAAAA_AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            )
            mock.enqueue(MockResponse().setResponseCode(503).setBody(outage))
            assertThrows(ChronicleCallException::class.java) { enroll() }
            mock.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "5").setBody(outage))
            val wait = assertThrows(UncheckedIOException::class.java) { enroll() }
            assertEquals(EnrollmentConsentWait::class.java, wait.cause?.javaClass)
            assertThrows(IOException::class.java) { mock.status("/other") }
        }
    }

    @Test fun typedOutageKeepsUsageAndPausesAllCallsOnlyOnItsOrigin() {
        MockWebServer().use { mock ->
            val root = mock.url("/").toString()
            fun upload() = UploadExecutor(context, db) {
                Utils.createRetrofitAdapter(root).create(ChronicleStudyApi::class.java)
            }.run()
            db.queueEntryData().insertEntry(validEntry(1))
            mock.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "5").setBody(outage))
            mock.enqueue(MockResponse().setResponseCode(503))
            assertEquals(1, upload())
            prepare()
            assertThrows(IOException::class.java) { mock.status("/other") }
            MockWebServer().use { other ->
                other.enqueue(MockResponse())
                assertEquals(200, other.status("/other"))
            }
            ShadowSystemClock.advanceBy(Duration.ofMillis(4999))
            assertEquals(1, upload())
            assertEquals(1, mock.requestCount)
            assertEquals(listOf(UUID(0, 1)), queued().map { it.clientEventId })
            assertEquals(0, db.localDataQuarantineDao().count("dataQueue"))
            ShadowSystemClock.advanceBy(Duration.ofMillis(1))
            assertEquals(1, upload())
            assertEquals(2, mock.requestCount)
            assertEquals(mock.takeRequest().body, mock.takeRequest().body)
        }
    }

    @Test fun throttlingAppliesToTheOperationAcrossIdsAndLeavesOtherRoutesAvailable() {
        MockWebServer().use { mock ->
            fun poll() = Utils.createRetrofitAdapter(mock.url("/").toString()).create(ChronicleStudyApi::class.java)
                .getDeviceParticipationStatus(UUID.randomUUID(), UUID.randomUUID().toString(), "device", "test-only")
            mock.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "Tue, 15 Dec 2026 11:03:00 GMT")
                .setHeader("Date", "Tue, 15 Dec 2026 11:00:00 GMT").setBody(outage))
            mock.enqueue(MockResponse())
            mock.enqueue(MockResponse().setResponseCode(429))
            assertThrows(ChronicleCallException::class.java) { poll() }
            assertEquals(200, mock.status("/other"))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(179))
            assertThrows(UncheckedIOException::class.java) { poll() }
            assertEquals(2, mock.requestCount)
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            assertThrows(ChronicleCallException::class.java) { poll() }
            assertEquals(3, mock.requestCount)
        }
    }

    @Test fun proxyOutageIsRouteOnlyAndOversizedSecondsAreCappedBeforeOkHttpRetries() {
        MockWebServer().use { mock ->
            mock.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "9".repeat(25)).setBody("busy"))
            mock.enqueue(MockResponse())
            mock.enqueue(MockResponse())
            assertEquals(503, mock.status("/usage"))
            assertEquals(200, mock.status("/settings"))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(3599))
            assertThrows(IOException::class.java) { mock.status("/usage?next=1") }
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            assertEquals(200, mock.status("/usage"))
            assertEquals(3, mock.requestCount)
        }
    }

    @Test fun dateWithoutServerClockWaitsOneMinuteAndInvalidHeaderDoesNotBlock() {
        MockWebServer().use { mock ->
            mock.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "Tue, 15 Dec 2026 11:03:00 GMT"))
            mock.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "invalid"))
            mock.enqueue(MockResponse())
            assertEquals(503, mock.status("/usage"))
            ShadowSystemClock.advanceBy(Duration.ofSeconds(59))
            assertThrows(IOException::class.java) { mock.status("/usage") }
            ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
            assertEquals(429, mock.status("/usage"))
            assertEquals(200, mock.status("/usage"))
        }
    }
}
