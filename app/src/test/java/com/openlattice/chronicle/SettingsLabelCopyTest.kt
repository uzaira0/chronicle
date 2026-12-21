package com.openlattice.chronicle

import android.app.Application
import android.content.res.Configuration
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The battery and "Keep Chronicle Active" dialogs tell the participant which Settings switch to use, so
 * each Android version must quote the label that version's Settings shows. Labels are AOSP
 * Settings / PermissionController strings at the matching releases (Latin American Spanish: values-es-rUS, plus Samsung One UI 8):
 *  - 8–14: IGNORE_BATTERY_OPTIMIZATION_SETTINGS opens "Battery optimization" (high_power_apps), whose
 *    filter starts on "Not optimized"; the per-app dialog offers "Don’t optimize" (ignore_optimizations_on).
 *  - 15+: the intent opens "App battery usage" (AppBatteryUsageActivity, app_battery_usage_title), the app
 *    page offers "Unrestricted", sometimes behind "Allow background usage".
 *  - Hibernation: 11 has the switch under App info > Permissions ("Remove permissions if app isn’t used");
 *    12 "Remove permissions and free up space"; 13–14 "Pause app activity if unused"; 15+ (app archiving
 *    on) "Manage app if unused".
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [26, 30, 31, 32, 33, 34, 35, 36])
class SettingsLabelCopyTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Test fun eachAndroidVersionNamesItsOwnSettingsLabels() {
        val sdk = Build.VERSION.SDK_INT
        for (language in listOf("en", "es")) {
            val localized = app.createConfigurationContext(
                Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(if (language == "es") "es-CL" else language)) })
            check(language, "battery", localized.getString(R.string.battery_optimization_exemption),
                battery(language, sdk), BATTERY.getValue(language).values.flatten())
            if (sdk >= Build.VERSION_CODES.R) {
                val text = localized.getString(R.string.hibernation_exemption)
                assertTrue(if (language == "es") "no se abre con regularidad" in text else "not opened regularly" in text)
                val spanish = language == "es"
                if (spanish) assertEquals("Mantener Chronicle activa", localized.getString(R.string.hibernation_exemption_header))
                assertEquals(sdk >= 31, if (spanish) "la pausa y le quita los permisos" in text else "pauses it" in text)
                assertTrue(if (spanish) "Puede llamarse" in text else "It may be called" in text)
                if (sdk >= 31) {
                    assertTrue(if (spanish) "Información de la aplicación" in text else "App info" in text)
                    assertFalse(if (spanish) "Permisos" in text else "Permissions" in text)
                }
                check(language, "hibernation", text,
                    hibernation(language, sdk), HIBERNATION.getValue(language).values.flatten())
            }
        }
    }

    private fun check(language: String, dialog: String, text: String, expected: List<String>, all: List<String>) {
        val sdk = Build.VERSION.SDK_INT
        expected.forEach { assertTrue("API $sdk $language $dialog text must name $it: $text", it in text) }
        (all - expected.toSet()).filter { it.startsWith("\"") }
            .forEach { assertFalse("API $sdk $language $dialog text names another version's $it: $text", it in text) }
    }

    private fun battery(language: String, sdk: Int) = BATTERY.getValue(language).let {
        when {
            sdk >= 35 -> it.getValue("35")
            else -> it.getValue("26")
        }
    }

    private fun hibernation(language: String, sdk: Int) = HIBERNATION.getValue(language).getValue(
        when {
            sdk >= 35 -> "35"
            sdk >= 33 -> "33"
            sdk >= 31 -> "31"
            else -> "30"
        })

    private companion object {
        val BATTERY = mapOf(
            "en" to mapOf(
                "26" to listOf("Battery optimization", "\"All apps\"", "\"Don’t optimize\""),
                "35" to listOf("\"Allow background usage\"", "\"Unrestricted\""),
            ),
            "es" to mapOf(
                "26" to listOf("Optimización de la batería", "\"Todas las apps\"", "\"No optimizar\""),
                "35" to listOf("\"Permitir uso en segundo plano\"", "\"Sin restricciones\"", "\"No restringido\""),
            ),
        )
        val HIBERNATION = mapOf(
            "en" to mapOf(
                "30" to listOf("Permissions", "\"Remove permissions if app isn’t used\""),
                "31" to listOf("\"Remove permissions and free up space\""),
                "33" to listOf("\"Pause app activity if unused\""),
                "35" to listOf("\"Manage app if unused\""),
            ),
            "es" to mapOf(
                "30" to listOf("Permisos", "\"Quitar los permisos si la app está en desuso\""),
                "31" to listOf("\"Quitar permisos y liberar espacio\""),
                "33" to listOf("\"Pausar actividad en la app si no se usa\""),
                "35" to listOf("\"Administrar la app si no se usa\"", "\"Administrar aplicación no usada\""),
            ),
        )
    }
}
