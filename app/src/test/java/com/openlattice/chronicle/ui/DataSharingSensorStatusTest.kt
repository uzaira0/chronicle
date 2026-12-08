package com.openlattice.chronicle.ui

import android.app.Application
import android.content.Context
import android.hardware.SensorManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.children
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.R
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.android.AndroidSensorSetting
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.capability.CollectionCapability
import com.openlattice.chronicle.collection.state.CollectionConsentCopy
import com.openlattice.chronicle.collection.state.CollectionModuleState
import com.openlattice.chronicle.collection.state.ParticipantDecision
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.StorageAdmission
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.preferences.SensorSettings
import com.openlattice.chronicle.sensors.SensorTypeMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorBuilder

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], qualifiers = "en")
public class DataSharingSensorStatusTest {
    @get:Rule public val workManagerRule: WorkManagerRule = WorkManagerRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    public fun everySensorRowDescribesHowItsReadingsAreRecorded() {
        assumeTrue(BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS)
        val sensors = AndroidSensorType.entries
        val sensorManager = shadowOf(context.getSystemService(SensorManager::class.java))
        sensors.forEach { sensor ->
            sensorManager.addSensor(SensorBuilder.newBuilder().setType(SensorTypeMapping.toAndroidType(sensor)).build())
        }
        AuditStores.install(context, enrolled = true, sensors.associate {
            AndroidCollectionSource.forSensor(it) to AndroidSourceSetting(enabled = true)
        })
        try {
            onPersistenceWorker {
                assertTrue(SensorSettings(context).applyResolvedSensors(sensors.associateWith {
                    AndroidSensorSetting(samplingRateHz = 5, dutyCycleActiveSeconds = 30, dutyCyclePeriodSeconds = 300)
                }))
                ResearchPersistenceGate.initialize(context)
            }
            val fragment = DataSharingFragment()
            withHostedFragment(fragment) { controller ->
                controller.visible()
                val list = fragment.requireView().findViewById<LinearLayout>(R.id.sensorToggleList)
                awaitDashboardUi { list.childCount == sensors.size }
                val linesBySensor = list.children.map { (it as LinearLayout).getChildAt(0) as TextView }
                    .associate { row ->
                        val lines = row.text.lines()
                        lines.first() to lines.filter { it.startsWith("Study setting:") || it.startsWith("Recorded when") }
                    }
                val expected = sensors.associate { sensor ->
                    val label = CollectionConsentCopy.label(context, AndroidCollectionSource.forSensor(sensor))
                    val policy = if (SensorTypeMapping.isContinuousSensor(sensor)) {
                        "Study setting: 5 Hz · 30s on / 270s off"
                    } else {
                        "Recorded when it changes"
                    }
                    label to listOf(policy)
                }
                assertEquals(expected, linesBySensor)
            }
        } finally {
            onPersistenceWorker {
                ResearchPersistenceGate.resetAfterLocalStoreRecovery()
                StorageAdmission.clear(context)
                EnrollmentTestStores.db?.close()
                EnrollmentTestStores.db = null
                EnrollmentTestStores.prefs = null
            }
        }
    }

    @Test
    public fun absentHardwareTakesPrecedenceOverMissingReconciledState() {
        assertEquals(
            "Sensor is not available on this device",
            sensorCollectionStatusText(state = null, isAvailable = false, capability = null, resolve = context::getString),
        )
    }

    @Test
    public fun availableSensorWithoutEnabledStudyStateIsNotCollected() {
        assertEquals(
            "Not collected by this study",
            sensorCollectionStatusText(state = null, isAvailable = true, capability = null, resolve = context::getString),
        )
    }

    @Test
    public fun acceptedRequiredAvailableSensorIsCollecting() {
        val state = CollectionModuleState(
            moduleId = AndroidCollectionSource.SENSOR_ACCELEROMETER,
            serverEnabled = true,
            decision = ParticipantDecision.ACCEPTED,
            decidedAtEpochMillis = 1L,
            requiredApplied = true,
            appliedVersion = 2,
        )

        assertEquals(
            "Required — collecting",
            sensorCollectionStatusText(state = state, isAvailable = true, capability = null, resolve = context::getString),
        )
    }

    @Test
    @Config(qualifiers = "es")
    public fun spanishAllowedStatusAgreesWithTheSensorName() {
        val state = CollectionModuleState.initial(AndroidCollectionSource.SENSOR_ACCELEROMETER).copy(
            serverEnabled = true,
            decision = ParticipantDecision.ACCEPTED,
        )
        val status = sensorCollectionStatusText(
            state, true, CollectionCapability.PermissionRequired("Se requiere permiso"), context::getString,
        )
        assertEquals("Permitido\nSe requiere permiso", status)
    }

    @Test
    public fun consentSwitchAgreesWithCopyForEveryModuleStateAndCapability() {
        val blocked = "Waiting for access"
        val capabilities = listOf(null, CollectionCapability.Ready,
            CollectionCapability.PermissionRequired(blocked), CollectionCapability.UserEnablementRequired(blocked),
            CollectionCapability.UnsupportedApi(29, blocked), CollectionCapability.UnsupportedDevice(blocked),
            CollectionCapability.ServiceUnavailable(blocked), CollectionCapability.PolicyDisabled(blocked),
            CollectionCapability.TemporaryFailure(blocked))
        val allowed = setOf("Allowed", "On — collecting", "Required — collecting")
        for (module in AndroidCollectionSource.entries) {
            val initial = CollectionModuleState.initial(module)
            val enabled = listOf(false, true).flatMap { required ->
                ParticipantDecision.entries.map { decision -> initial.copy(serverEnabled = true, decision = decision, requiredApplied = required) }
            }
            for (state in enabled + initial + initial.copy(unavailable = true)) {
                assertConsentStatus(state, capabilities, allowed)
            }
        }
    }

    private fun assertConsentStatus(
        state: CollectionModuleState,
        capabilities: List<CollectionCapability?>,
        allowed: Set<String>,
    ) {
        for (capability in capabilities) {
            val status = collectionRowStatusText(state, true, capability, context::getString,
                CollectionStopState(), R.string.ds_status_off)
            assertEquals(
                "${state.moduleId} $state $capability: $status",
                state.collectsWhenEnrolled,
                status.lineSequence().first() in allowed,
            )
            if (state.collectsWhenEnrolled) assertFalse(status.startsWith("Off —"))
        }
    }
}
