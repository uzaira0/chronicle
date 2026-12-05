package com.openlattice.chronicle.ui

import android.app.AppOpsManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.view.ViewGroup
import androidx.core.view.descendants
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.EnrollmentTestStores
import com.openlattice.chronicle.MainActivity
import com.openlattice.chronicle.R
import com.openlattice.chronicle.WorkManagerRule
import com.openlattice.chronicle.audit.AuditStores
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.capability.DistributionChannel
import com.openlattice.chronicle.collection.capability.DistributionModulePolicy
import com.openlattice.chronicle.collection.permissions.ModulePermissions
import com.openlattice.chronicle.collection.state.ResearchPersistenceGate
import com.openlattice.chronicle.collection.state.StorageAdmission
import com.openlattice.chronicle.collection.state.onPersistenceWorker
import com.openlattice.chronicle.serialization.JsonSerializer
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorBuilder

/**
 * Play ships the open artifact, and until version 95 it could not count steps: its merged manifest declared no
 * ACTIVITY_RECOGNITION (only research's collection-activity did) and its approved registry had no sensor_step_counter,
 * so Android could never show the physical activity dialog and a study asking for steps was refused at enrollment.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OpenStepCounterAccessTest {
    @get:Rule val workManagerRule = WorkManagerRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before fun enrolledWithTheStepCounterAndNoPhysicalActivityPermission() {
        AuditStores.install(context, true, mapOf(
            AndroidCollectionSource.SENSOR_STEP_COUNTER to AndroidSourceSetting(enabled = true),
        ))
        val app = context as Application
        shadowOf(app).denyPermissions(ModulePermissions.ACTIVITY_RECOGNITION)
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        context.getSharedPreferences("runtime_permission_requests", Context.MODE_PRIVATE).edit().clear().commit()
        shadowOf(context.getSystemService(AppOpsManager::class.java)).setMode(AppOpsManager.OPSTR_GET_USAGE_STATS,
            context.applicationInfo.uid, context.packageName, AppOpsManager.MODE_ALLOWED)
        shadowOf(context.getSystemService(SensorManager::class.java))
            .addSensor(SensorBuilder.newBuilder().setType(Sensor.TYPE_STEP_COUNTER).build())
        onPersistenceWorker { ResearchPersistenceGate.initialize(context) }
    }

    @After fun close() = onPersistenceWorker {
        ResearchPersistenceGate.resetAfterLocalStoreRecovery()
        StorageAdmission.clear(context)
        EnrollmentTestStores.db?.close()
        EnrollmentTestStores.db = null
        EnrollmentTestStores.prefs = null
    }

    @Test fun theOpenManifestDeclaresThePermissionAndItsRegistryApprovesTheStepCounterWithIt() {
        val requested = context.packageManager
            .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty().toSet()
        assertTrue("merged open manifest: $requested", ModulePermissions.ACTIVITY_RECOGNITION in requested)

        assertTrue(AndroidCollectionSource.SENSOR_STEP_COUNTER.id in BuildConfig.DISTRIBUTION_APPROVED_MODULE_IDS.split(','))
        assertTrue(DistributionModulePolicy.supports(DistributionChannel.OPEN, AndroidCollectionSource.SENSOR_STEP_COUNTER))
        val registry = listOf(File("src/open/assets/approved-module-registry.json"),
            File("app/src/open/assets/approved-module-registry.json")).first(File::isFile)
        val module = (checkNotNull(JsonSerializer.fromJson<Map<String, Any>>(registry.readText()))["modules"] as List<*>)
            .map { it as Map<*, *> }.single { it["id"] == AndroidCollectionSource.SENSOR_STEP_COUNTER.id }
        assertTrue(ModulePermissions.ACTIVITY_RECOGNITION in (module["permissions"] as List<*>))
    }

    @Test fun afterEnrollmentTheAccessStepAsksForThePhysicalActivityPermission() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            awaitDashboardUi { shadowOf(controller.get()).lastRequestedPermission != null }
            assertEquals(listOf(ModulePermissions.ACTIVITY_RECOGNITION),
                checkNotNull(shadowOf(controller.get()).lastRequestedPermission).requestedPermissions.toList())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun theDataSharingGrantAccessRowAsksForThePhysicalActivityPermission() {
        val controller = Robolectric.buildActivity(MainActivity::class.java,
            Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_SELECT_TAB, R.id.nav_data_sharing)).create()
        // The startup step has had its turn this app open, so only the row can ask.
        controller.get().onCollectionAccessRequested()
        controller.start().resume().visible()
        try {
            fun grantAccess() = controller.get().findViewById<ViewGroup>(R.id.mainFragmentContainer).descendants
                .filterIsInstance<MaterialButton>()
                .filter { it.contentDescription == context.getString(R.string.ds_grant_access_cd) && it.isShown }.toList()
            awaitDashboardUi { grantAccess().isNotEmpty() }
            assertNull(shadowOf(controller.get()).lastRequestedPermission)
            assertTrue(grantAccess().single().performClick())
            assertEquals(listOf(ModulePermissions.ACTIVITY_RECOGNITION),
                checkNotNull(shadowOf(controller.get()).lastRequestedPermission).requestedPermissions.toList())
        } finally { controller.pause().stop().destroy() }
    }
}
