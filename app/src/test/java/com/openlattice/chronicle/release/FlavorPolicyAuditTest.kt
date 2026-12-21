package com.openlattice.chronicle.release

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import android.content.res.Configuration
import com.openlattice.chronicle.R
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.capability.DistributionChannel
import com.openlattice.chronicle.collection.capability.DistributionModulePolicy
import com.openlattice.chronicle.collection.settings.SENSOR_SOURCES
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
     * Settings History includes screen dimensions in pixels, density and rotation. Chronicle sends the hardware
     * sensor list only while the study collects a hardware sensor. Every flavor discloses both in each language.
     */
    @Test fun everyFlavorDisclosesTheScreenFieldsAndWhenTheSensorListIsSent() {
        assumeTrue(DistributionModulePolicy.supports(AndroidCollectionSource.DEVICE_SETTINGS))
        val sensorFlavor = SENSOR_SOURCES.any { DistributionModulePolicy.supports(it) }
        val phrases = mapOf(
            "en" to listOf("screen's size in pixels, pixel density and rotation") +
                if (sensorFlavor) listOf("hardware sensors the device has, while the study collects a hardware sensor") else emptyList(),
            "es" to listOf("tamaño de la pantalla en píxeles, su densidad de píxeles y su rotación") +
                if (sensorFlavor) {
                    listOf("sensores de hardware del dispositivo, mientras el estudio recopila algún sensor de hardware")
                } else {
                    emptyList()
                },
        )
        phrases.forEach { (language, required) ->
            val localized = context.createConfigurationContext(
                Configuration(context.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) })
            val policy = localized.getString(R.string.platform_privacy_policy_full)
            required.forEach { assertTrue("$language policy must say '$it'", it in policy) }
        }
    }
}
