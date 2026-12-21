package com.openlattice.chronicle.services.upload

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.BuildConfig
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A copy of the app that Google Play did not install learns of a newer build only from its study server: one HEAD of the
 * hosted file, at most once a day by time since boot, and never a download. A Play install never asks.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class HostedBuildTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val server = MockWebServer()
    private lateinit var url: String

    @Before
    fun start() {
        server.start()
        url = "http://localhost:${server.port}"
        HostedBuild.clear(context)
    }

    @After
    fun stop() {
        HostedBuild.clear(context)
        server.shutdown()
    }

    private fun hosting(build: String?) = server.enqueue(MockResponse().setResponseCode(200).apply {
        if (build != null) setHeader(HostedBuild.HEADER, build)
    })

    @Test
    fun aNewerHostedBuildIsOfferedWithTheDownloadPageAndNothingIsDownloaded() {
        hosting((BuildConfig.VERSION_CODE + 1).toString())
        HostedBuild.refresh(context, url)
        val request = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("HEAD", request.method)
        assertEquals(HostedBuild.FILE_PATH, request.path)
        assertEquals(BuildConfig.VERSION_CODE + 1, HostedBuild.offered(context, url))
        assertEquals("$url/download-app", HostedBuild.page(url))
    }

    @Test
    fun theSameOrAnOlderBuildOrNoHeaderOffersNothing() {
        for (build in listOf(BuildConfig.VERSION_CODE.toString(), (BuildConfig.VERSION_CODE - 1).toString(), null, "not-a-number")) {
            HostedBuild.clear(context)
            hosting(build)
            HostedBuild.refresh(context, url)
            assertNull("hosted build $build", HostedBuild.offered(context, url))
        }
    }

    @Test
    fun theServerIsAskedAtMostOnceADay() {
        hosting((BuildConfig.VERSION_CODE + 1).toString())
        HostedBuild.refresh(context, url)
        HostedBuild.refresh(context, url)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun anotherServersAnswerIsNotOffered() {
        hosting((BuildConfig.VERSION_CODE + 1).toString())
        HostedBuild.refresh(context, url)
        assertNull(HostedBuild.offered(context, "http://localhost:${server.port + 1}"))
    }

    @Test
    fun aCopyInstalledByGooglePlayNeverAsks() {
        shadowOf(context.packageManager).setInstallSourceInfo(context.packageName, "com.android.vending", "com.android.vending")
        hosting((BuildConfig.VERSION_CODE + 1).toString())
        HostedBuild.refresh(context, url)
        assertEquals(0, server.requestCount)
        assertNull(HostedBuild.offered(context, url))
    }

    @Test
    fun aDayIsCountedByTimeSinceBootSoClockChangesDoNotMoveIt() {
        val day = HostedBuild.DAY_MS
        val saved = "3:1000:${10 * day}"
        assertFalse("clock set a week forward", HostedBuild.due(saved, 3, 1000 + 60_000, 17 * day))
        assertFalse("clock set a week back", HostedBuild.due(saved, 3, 1000 + 60_000, 3 * day))
        assertTrue("a day since boot time", HostedBuild.due(saved, 3, 1000 + day, 10 * day))
        assertTrue("never asked", HostedBuild.due(null, 3, 0, 0))
        assertTrue("unreadable", HostedBuild.due("x:y:z", 3, 0, 0))
        // After a restart: the clock's passage, at least the time since boot and at most a day.
        assertFalse("restart, an hour by the clock", HostedBuild.due(saved, 4, 60_000, 10 * day + 3_600_000))
        assertTrue("restart, two days by the clock", HostedBuild.due(saved, 4, 60_000, 12 * day))
        assertFalse("restart, clock set back", HostedBuild.due(saved, 4, 60_000, 9 * day))
        assertTrue("restart, up a day since boot", HostedBuild.due(saved, 4, day, 9 * day))
    }
}
