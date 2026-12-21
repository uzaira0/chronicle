package com.openlattice.chronicle.collection.state

import android.content.Context
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.openlattice.chronicle.R
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Rotating mid-wizard keeps the current step and the decisions already made. */
@RunWith(RobolectricTestRunner::class)
class OrientationRecreationTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test fun originalUsageDisclosureSurvivesRecreationBeforeEnrollment() {
        AuditStores.install(context, enrolled = false)
        val plan = ConsentPlan(required = listOf(AndroidCollectionSource.USAGE_EVENTS), optional = emptyList())
        val intent = CollectionOrientationActivity.intent(context, plan, originalChronicle = true)
        ActivityScenario.launch<CollectionOrientationActivity>(intent).use { scenario ->
            scenario.recreate()
            scenario.onActivity { activity ->
                val notices = activity.getString(R.string.consent_original_usage_collects_3)
                val group = activity.findViewById<android.view.ViewGroup>(R.id.orientationCollects)
                val matches = arrayListOf<android.view.View>()
                group.findViewsWithText(matches, notices, android.view.View.FIND_VIEWS_WITH_TEXT)
                assertEquals(1, matches.size)
            }
        }
    }

    @Test fun stepAndDecisionsSurviveRecreation() {
        AuditStores.install(context, enrolled = false)
        val plan = ConsentPlan(
            required = listOf(AndroidCollectionSource.USAGE_EVENTS),
            optional = listOf(AndroidCollectionSource.BATTERY),
        )
        ActivityScenario.launch<CollectionOrientationActivity>(CollectionOrientationActivity.intent(context, plan)).use { scenario ->
            scenario.onActivity { it.findViewById<MaterialButton>(R.id.orientationAccept).performClick() }
            scenario.recreate()
            scenario.onActivity { activity ->
                val progress = ViewModelProvider(activity)[CollectionOrientationActivity.Progress::class.java]
                assertEquals(1, progress.current)
                assertEquals(setOf(AndroidCollectionSource.USAGE_EVENTS), progress.accepted.toSet())
                assertTrue(activity.findViewById<TextView>(R.id.orientationStep).text.endsWith(" · 2 of 2"))
            }
        }
    }
}
