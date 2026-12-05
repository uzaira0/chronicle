package com.openlattice.chronicle.collection.activity

import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.collection.state.LocalSourceIdMigration
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A research phone updated from a build that registered sleep and activity transitions under `sleep` and
 * `activity_recognition` has that registration cancelled: the receiver drops deliveries naming an old id, and the next
 * collection run registers again under the source id.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class RetiredActivityRegistrationTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun freshProcess() = LocalSourceIdMigration.resetForTest()
    @After fun forget() = LocalSourceIdMigration.resetForTest()

    /** The PendingIntent the build before per-platform source ids made: old id in the data URI, request code 0xC04E + 24. */
    private fun oldSleepRegistration(flags: Int): PendingIntent? = PendingIntent.getBroadcast(context, 0xC04E + 24,
        Intent(context, SleepActivityReceiver::class.java)
            .setAction(SleepActivityReceiver.ACTION_SLEEP_ACTIVITY)
            .setData(Uri.parse("chronicle://activity-registration/sleep/${Uri.encode("scope:1")}")),
        flags or PendingIntent.FLAG_MUTABLE)

    @Test fun theOldSleepRegistrationIsCancelledAndForgotten() {
        assertNotNull(oldSleepRegistration(PendingIntent.FLAG_UPDATE_CURRENT))
        context.getSharedPreferences(ACTIVITY_REGISTRATION_PREFS, Context.MODE_PRIVATE).edit()
            .putString("sleep", "scope:1").commit()

        LocalSourceIdMigration.ensure(context)

        assertNull("the retired registration is cancelled", oldSleepRegistration(PendingIntent.FLAG_NO_CREATE))
        assertTrue(context.getSharedPreferences(ACTIVITY_REGISTRATION_PREFS, Context.MODE_PRIVATE).all.isEmpty())
    }
}
