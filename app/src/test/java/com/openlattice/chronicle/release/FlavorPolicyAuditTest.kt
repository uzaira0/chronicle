package com.openlattice.chronicle.release

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import android.content.res.Configuration
import com.openlattice.chronicle.R
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.capability.DistributionChannel
import com.openlattice.chronicle.collection.capability.DistributionModulePolicy
import java.util.Locale
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class FlavorPolicyAuditTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    @Test fun openPolicyDescribesItsApprovedCapabilities() {
        assumeTrue(DistributionChannel.current() == DistributionChannel.OPEN)
        val policy = context.getString(R.string.platform_privacy_policy_full)
        assertFalse(policy.contains("this non-Play research variant"))
        assertFalse(policy.contains("read-only Health Connect records"))
        assertFalse(policy.contains("media title, artist, and album"))
        assertFalse(policy.contains("whether a call is active"))
    }

    /**
     * The sensor availability report carries the screen's size in pixels, density and rotation (launch audit 2026-10-20,
     * legal-compliance P2: the policy named only the sensor list), so every flavor that sends it says so, in each language.
     */
    @Test fun aFlavorThatReportsSensorAvailabilityDisclosesTheScreenContext() {
        assumeTrue(DistributionModulePolicy.supports(AndroidCollectionSource.SENSOR_AVAILABILITY))
        val phrases = mapOf(
            "en" to listOf("hardware sensors the device has", "size in pixels", "pixel density", "rotation"),
            "es" to listOf("sensores de hardware del dispositivo", "tamaño de la pantalla en píxeles", "densidad de píxeles", "rotación"),
        )
        phrases.forEach { (language, required) ->
            val localized = context.createConfigurationContext(
                Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) })
            val policy = localized.getString(R.string.platform_privacy_policy_full)
            required.forEach { assertTrue("$language policy must say '$it'", it in policy) }
        }
    }
}
