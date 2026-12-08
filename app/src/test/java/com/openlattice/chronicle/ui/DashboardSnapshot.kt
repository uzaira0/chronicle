package com.openlattice.chronicle.ui

import android.content.Context
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.openlattice.chronicle.R
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController

internal data class DashboardSnapshot(
    val studyId: UUID?,
    val participantId: String,
    val participationStop: ParticipationStop?,
    val collection: CollectionStatusSummary,
    val serverHealth: ServerHealthSummary,
    val servers: List<UploadServerSummary>,
)

internal suspend fun DashboardDataRepository.load(context: Context): DashboardSnapshot = withContext(Dispatchers.IO) {
    val app = context.applicationContext
    val enrollment = enrollment(app)
    DashboardSnapshot(
        enrollment.studyId, enrollment.participantId, enrollment.stop,
        collectionSummary(app, collectionModules(app), enrollment.stop),
        serverHealth(app), servers(app),
    )
}

internal inline fun withHostedFragment(
    fragment: Fragment,
    block: (ActivityController<AppCompatActivity>) -> Unit,
) {
    val controller = Robolectric.buildActivity(AppCompatActivity::class.java)
    controller.get().setTheme(R.style.AppTheme)
    controller.create()
    controller.get().supportFragmentManager.beginTransaction()
        .replace(android.R.id.content, fragment).commitNow()
    controller.start().resume()
    try { block(controller) }
    finally { controller.pause().stop().destroy() }
}

internal fun awaitDashboardUi(attempts: Int = 200, condition: () -> Boolean) {
    repeat(attempts) {
        shadowOf(Looper.getMainLooper()).idle()
        if (condition()) return
        Thread.sleep(10)
    }
    assertTrue("Dashboard did not render the expected state", condition())
}
