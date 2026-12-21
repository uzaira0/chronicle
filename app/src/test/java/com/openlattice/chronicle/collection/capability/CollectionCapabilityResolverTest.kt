package com.openlattice.chronicle.collection.capability

import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.permissions.ModulePermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionCapabilityResolverTest {

    private val amazonSupportedModules = setOf(
        AndroidCollectionSource.USAGE_EVENTS,
        AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS,
        AndroidCollectionSource.DEVICE_LIFECYCLE,
        AndroidCollectionSource.USER_IDENTIFICATION,
        AndroidCollectionSource.UPLOAD_DIAGNOSTICS,
        AndroidCollectionSource.BATTERY,
        AndroidCollectionSource.CONNECTIVITY,
        AndroidCollectionSource.DEVICE_SETTINGS,
        AndroidCollectionSource.NOTIFICATIONS,
        AndroidCollectionSource.QUESTIONNAIRE,
    )

    @Test
    fun missingHardwareSensorIsUnsupportedDevice() {
        val environment = ready.copy(availableSensors = emptySet())

        val result = CollectionCapabilityResolver.resolve(
            AndroidCollectionSource.SENSOR_ACCELEROMETER,
            environment,
        )

        assertTrue(result is CollectionCapability.UnsupportedDevice)
        assertTrue(result.message.contains("Accelerometer"))
    }

    @Test
    fun amazonCapabilitySetIsExactlyTheMinimalRegistry() {
        assertEquals(amazonSupportedModules, DistributionModulePolicy.amazonSupportedModules)
        AndroidCollectionSource.entries.filter { it.active }.forEach { moduleId ->
            val result = resolve(moduleId, amazonReady)
            if (moduleId in amazonSupportedModules) {
                assertEquals("${moduleId.id} must remain available", CollectionCapability.Ready, result)
            } else {
                assertTrue("${moduleId.id} must be policy-disabled in Amazon, but was $result",
                    result is CollectionCapability.PolicyDisabled)
            }
        }
    }

    private val ready = CapabilityEnvironment(
        sdkInt = 36,
        distribution = DistributionChannel.RESEARCH,
        googleServicesAvailable = true,
        healthConnectAvailable = true,
        healthConnectGranted = true,
        usageAccessGranted = true,
        grantedRuntimePermissions = setOf(ModulePermissions.ACTIVITY_RECOGNITION),
        notificationListenerEnabled = true,
        accessibilityEnabled = true,
        // A full-channel device: the fixture must not depend on which flavor runs the test.
        restrictedCollectorsCompiledIn = true,
    )
    private val amazonReady = ready.copy(distribution = DistributionChannel.AMAZON)

    @Test
    fun amazonPolicyDisablesRestrictedModulesBeforeServiceChecks() {
        val fire = ready.copy(distribution = DistributionChannel.AMAZON)

        assertTrue(resolve(AndroidCollectionSource.SLEEP_SEGMENTS, fire) is CollectionCapability.PolicyDisabled)
        assertTrue(resolve(AndroidCollectionSource.ACTIVITY_RECOGNITION, fire) is CollectionCapability.PolicyDisabled)
        assertTrue(resolve(AndroidCollectionSource.HEALTH_CONNECT, fire) is CollectionCapability.PolicyDisabled)
    }

    @Test
    fun healthConnectReportsApiAndServiceBoundaries() {
        val api27 = ready.copy(sdkInt = 27)
        val missingService = ready.copy(healthConnectAvailable = false)

        if (!BuildConfig.HAS_HEALTH_CONNECT) {
            assertTrue(
                resolve(AndroidCollectionSource.HEALTH_CONNECT, ready) is CollectionCapability.PolicyDisabled,
            )
            return
        }

        assertEquals(28, (resolve(AndroidCollectionSource.HEALTH_CONNECT, api27) as CollectionCapability.UnsupportedApi).minimumApi)
        assertTrue(resolve(AndroidCollectionSource.HEALTH_CONNECT, missingService) is CollectionCapability.ServiceUnavailable)
        assertTrue(
            resolve(AndroidCollectionSource.HEALTH_CONNECT, ready.copy(healthConnectGranted = false))
                is CollectionCapability.PermissionRequired,
        )
    }

    @Test
    fun activityRecognitionPermissionIsRuntimeOnlyFromApi29() {
        val noRuntimeGrant = ready.copy(grantedRuntimePermissions = emptySet())

        assertEquals(
            CollectionCapability.Ready,
            resolve(AndroidCollectionSource.ACTIVITY_RECOGNITION, noRuntimeGrant.copy(sdkInt = 28)),
        )
        assertTrue(
            resolve(AndroidCollectionSource.ACTIVITY_RECOGNITION, noRuntimeGrant.copy(sdkInt = 29))
                is CollectionCapability.PermissionRequired,
        )
    }

    @Test
    fun specialAccessesHaveDistinctEnablementStates() {
        assertTrue(
            resolve(AndroidCollectionSource.USAGE_EVENTS, ready.copy(usageAccessGranted = false))
                is CollectionCapability.UserEnablementRequired,
        )
        assertTrue(
            resolve(AndroidCollectionSource.NOTIFICATION_ACTIVITY, ready.copy(notificationListenerEnabled = false))
                is CollectionCapability.UserEnablementRequired,
        )
        assertTrue(
            resolve(AndroidCollectionSource.ACCESSIBILITY_INTERACTION, ready.copy(accessibilityEnabled = false))
                is CollectionCapability.UserEnablementRequired,
        )
    }

    @Test
    fun missingGoogleServicesIsNotReportedAsReady() {
        val result = resolve(AndroidCollectionSource.SLEEP_SEGMENTS, ready.copy(googleServicesAvailable = false))

        assertTrue(result is CollectionCapability.ServiceUnavailable)
        assertTrue(result.message.contains("Google Play Services"))
    }

    private fun resolve(
        moduleId: AndroidCollectionSource,
        environment: CapabilityEnvironment,
    ): CollectionCapability = CollectionCapabilityResolver.resolve(moduleId, environment)
}
