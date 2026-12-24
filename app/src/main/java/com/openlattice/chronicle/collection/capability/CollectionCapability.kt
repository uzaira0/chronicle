package com.openlattice.chronicle.collection.capability

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.SensorManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.openlattice.chronicle.BuildConfig
import com.openlattice.chronicle.R
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidFlavour
import com.openlattice.chronicle.collection.DistributionActivityHealth
import com.openlattice.chronicle.collection.DistributionSpecialAccess
import com.openlattice.chronicle.collection.permissions.ModulePermissions
import com.openlattice.chronicle.collection.permissions.PermissionKind
import com.openlattice.chronicle.collection.state.CaptureRegistrationStatus
import com.openlattice.chronicle.hasUsageSettingPermission
import com.openlattice.chronicle.sensors.SensorTypeMapping
import com.openlattice.chronicle.services.notifications.IdentifyDeviceUser
import com.openlattice.chronicle.services.notifications.hasNotificationListenerAccess
import com.openlattice.chronicle.services.notifications.identifyDeviceUserState
import com.openlattice.chronicle.ui.CopyResolver
import com.openlattice.chronicle.ui.englishCopy
import com.openlattice.chronicle.collection.settings.SENSOR_SOURCES

public enum class DistributionChannel(public val minimalPublic: Boolean, public val flavour: AndroidFlavour) {
    AMAZON(minimalPublic = true, flavour = AndroidFlavour.amazon),
    RESEARCH(minimalPublic = false, flavour = AndroidFlavour.research),
    OPEN(minimalPublic = false, flavour = AndroidFlavour.open);

    public companion object {
        private val configured = valueOf(BuildConfig.DISTRIBUTION_CHANNEL)

        public fun current(): DistributionChannel = configured
    }
}

/**
 * Distribution-level collection boundary. The Amazon artifact intentionally carries only the
 * smallest useful research surface: app usage and its Usage Access types, basic device telemetry,
 * upload diagnostics, the unlock-identification prompt and questionnaire reminders.
 */
internal object DistributionModulePolicy {
    internal fun supports(moduleId: AndroidCollectionSource): Boolean = supports(DistributionChannel.current(), moduleId)

    /** Generated from `src/amazon/assets/approved-module-registry.json` at build time. */
    internal val amazonSupportedModules: Set<AndroidCollectionSource> =
        approvedModules(BuildConfig.AMAZON_APPROVED_MODULE_IDS)

    /** Generated from this flavor's approved-module registry; research has no allowlist. */
    private val distributionSupportedModules: Set<AndroidCollectionSource> =
        approvedModules(BuildConfig.DISTRIBUTION_APPROVED_MODULE_IDS)

    private fun approvedModules(moduleIds: String): Set<AndroidCollectionSource> =
        moduleIds.split(',')
            .filter(String::isNotBlank)
            .mapTo(linkedSetOf()) { moduleId ->
                requireNotNull(AndroidCollectionSource.fromIdOrNull(moduleId)) {
                    "Unknown module in the approved registry: $moduleId"
                }
            }

    /**
     * Modules whose collectors, services and OS special accesses ship only behind
     * `ALLOW_RESTRICTED_RESEARCH_PERMISSIONS`: the sensor service, the accessibility collector,
     * the notification listener and the GMS activity/sleep registration. A build with that flag
     * off never starts them.
     */
    internal val restrictedResearchModules: Set<AndroidCollectionSource> = setOf(
        AndroidCollectionSource.ACCESSIBILITY_INTERACTION,
        AndroidCollectionSource.AUDIO_ACTIVITY,
        AndroidCollectionSource.AUDIO_CONTENT,
        AndroidCollectionSource.NOTIFICATION_ACTIVITY,
        AndroidCollectionSource.SLEEP_SEGMENTS,
        AndroidCollectionSource.ACTIVITY_RECOGNITION,
    ) + SENSOR_SOURCES

    /**
     * Amazon and Open require registry approval. Research has no allowlist. Open and
     * Research also require the restricted collectors for modules whose runtime uses them.
     */
    internal fun supports(distribution: DistributionChannel, moduleId: AndroidCollectionSource): Boolean =
        supports(distribution, moduleId, BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS)

    internal fun supports(
        distribution: DistributionChannel,
        moduleId: AndroidCollectionSource,
        restrictedCollectorsCompiledIn: Boolean,
    ): Boolean =
        when (distribution) {
            DistributionChannel.AMAZON -> moduleId in amazonSupportedModules
            DistributionChannel.OPEN -> moduleId in distributionSupportedModules &&
                (restrictedCollectorsCompiledIn || moduleId !in restrictedResearchModules)
            DistributionChannel.RESEARCH ->
                restrictedCollectorsCompiledIn || moduleId !in restrictedResearchModules
        }
}

public sealed interface CollectionCapability {
    public val message: String

    public data object Ready : CollectionCapability {
        override val message: String = "Ready"
    }

    public data class PermissionRequired(override val message: String) : CollectionCapability
    public data class UserEnablementRequired(override val message: String) : CollectionCapability
    public data class UnsupportedApi(public val minimumApi: Int, override val message: String) : CollectionCapability
    public data class UnsupportedDevice(override val message: String) : CollectionCapability
    public data class ServiceUnavailable(override val message: String) : CollectionCapability
    public data class PolicyDisabled(override val message: String) : CollectionCapability
    public data class TemporaryFailure(override val message: String) : CollectionCapability

    public val canCollectNow: Boolean get() = this is Ready

    public val canRequestAccess: Boolean get() = this is PermissionRequired || this is UserEnablementRequired
}

public data class CapabilityEnvironment(
    val sdkInt: Int,
    val distribution: DistributionChannel,
    val googleServicesAvailable: Boolean,
    val healthConnectAvailable: Boolean,
    val healthConnectGranted: Boolean,
    val usageAccessGranted: Boolean,
    val grantedRuntimePermissions: Set<String>,
    val notificationListenerEnabled: Boolean,
    val accessibilityEnabled: Boolean,
    val availableSensors: Set<AndroidSensorType> = AndroidSensorType.entries.toSet(),
    // Restricted collectors compiled in (DistributionModulePolicy); a unit test may describe any channel on any flavor.
    val restrictedCollectorsCompiledIn: Boolean = BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS,
    val failedCaptureRegistrations: Set<AndroidCollectionSource> = emptySet(),
    val identifyDeviceUser: IdentifyDeviceUser = IdentifyDeviceUser.ON,
)

private val ENGLISH_CAPABILITY: CopyResolver = englishCopy(
    mapOf(
        R.string.cap_not_in_play to "%s is not included in this minimal release",
        R.string.cap_sensor_unavailable to "%s is not available on this device",
        R.string.cap_optional_not_included to "This optional module is not included in this distribution",
        R.string.cap_hc_fire_os to "Health Connect is not available on Fire OS",
        R.string.cap_hc_android_9 to "Health Connect requires Android 9 or later",
        R.string.cap_hc_not_installed to "Health Connect is not installed or available",
        R.string.cap_hc_access_required to "Health Connect access is required",
        R.string.cap_gms_fire_os to "%s requires Google Play Services and is unavailable on Fire OS",
        R.string.cap_gms_required to "%s requires Google Play Services",
        R.string.cap_usage_access to "Usage Access must be enabled in Settings",
        R.string.cap_identify_unshared to "Off because this device isn’t shared",
        R.string.cap_identify_off to "Waiting for you to turn on Identify device user in Settings",
        R.string.cap_identify_paused to "Waiting for notifications. Go to Settings and tap Open Notification Settings.",
        R.string.cap_device_permission to "Device permission is required",
        R.string.cap_notification_access to "Notification access must be enabled in Settings",
        R.string.cap_accessibility to "Chronicle accessibility access must be enabled",
        R.string.cap_capture_retry to "Capture is temporarily unavailable. Chronicle will retry; review Android access in Data Sharing.",
        R.string.cap_sleep_collection to "Sleep collection",
        R.string.cap_activity_recognition to "Activity recognition",
    ),
)

public object CollectionCapabilityResolver {
    private val usageModules = setOf(
        AndroidCollectionSource.USAGE_EVENTS,
        AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS,
        AndroidCollectionSource.APP_NETWORK_USAGE,
        AndroidCollectionSource.NOTIFICATIONS,
    )
    private val googleModules = setOf(AndroidCollectionSource.SLEEP_SEGMENTS, AndroidCollectionSource.ACTIVITY_RECOGNITION)

    public fun snapshot(context: Context): CapabilityEnvironment {
        val appContext = context.applicationContext
        val activeRuntimePermissions = ModulePermissions.runtimePermissionsFor(
            AndroidCollectionSource.entries,
            Build.VERSION.SDK_INT,
        )
        return CapabilityEnvironment(
            sdkInt = Build.VERSION.SDK_INT,
            distribution = DistributionChannel.current(),
            googleServicesAvailable = BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS &&
                DistributionActivityHealth.activityRecognitionAvailable(appContext),
            healthConnectAvailable = BuildConfig.HAS_HEALTH_CONNECT && DistributionActivityHealth.healthConnectAvailable(appContext),
            healthConnectGranted = BuildConfig.HAS_HEALTH_CONNECT && DistributionActivityHealth.healthConnectGranted(appContext),
            usageAccessGranted = hasUsageSettingPermission(appContext),
            failedCaptureRegistrations = CaptureRegistrationStatus.failedModules(appContext),
            grantedRuntimePermissions = activeRuntimePermissions.filterTo(linkedSetOf()) {
                ContextCompat.checkSelfPermission(appContext, it) == PackageManager.PERMISSION_GRANTED
            },
            notificationListenerEnabled = hasNotificationListenerAccess(appContext),
            accessibilityEnabled = BuildConfig.ALLOW_RESTRICTED_RESEARCH_PERMISSIONS &&
                DistributionSpecialAccess.interactionAccessibilityEnabled(appContext),
            availableSensors = availableSensors(appContext),
            identifyDeviceUser = identifyDeviceUserState(appContext),
        )
    }

    public fun availableSensors(context: Context): Set<AndroidSensorType> {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        return AndroidSensorType.entries.filterTo(linkedSetOf()) { sensorType ->
            sensorManager?.getDefaultSensor(SensorTypeMapping.toAndroidType(sensorType)) != null
        }
    }

    private fun CopyResolver.text(id: Int, vararg args: Any): String = invoke(id, args)

    private fun serviceCapability(
        moduleId: AndroidCollectionSource,
        environment: CapabilityEnvironment,
        copy: CopyResolver,
    ): CollectionCapability? {
        return when {
            moduleId == AndroidCollectionSource.HEALTH_CONNECT -> when {
                !BuildConfig.HAS_HEALTH_CONNECT -> CollectionCapability.PolicyDisabled(copy.text(R.string.cap_optional_not_included))
                environment.distribution == DistributionChannel.AMAZON -> CollectionCapability.ServiceUnavailable(copy.text(R.string.cap_hc_fire_os))
                environment.sdkInt < Build.VERSION_CODES.P ->
                    CollectionCapability.UnsupportedApi(Build.VERSION_CODES.P, copy.text(R.string.cap_hc_android_9))
                !environment.healthConnectAvailable -> CollectionCapability.ServiceUnavailable(copy.text(R.string.cap_hc_not_installed))
                !environment.healthConnectGranted -> CollectionCapability.PermissionRequired(copy.text(R.string.cap_hc_access_required))
                else -> null
            }
            moduleId in googleModules -> when {
                environment.distribution == DistributionChannel.AMAZON ->
                    CollectionCapability.ServiceUnavailable(copy.text(R.string.cap_gms_fire_os, moduleLabel(moduleId, copy)))
                !environment.googleServicesAvailable ->
                    CollectionCapability.ServiceUnavailable(copy.text(R.string.cap_gms_required, moduleLabel(moduleId, copy)))
                else -> null
            }
            else -> null
        }
    }

    /**
     * The first reason [moduleId] cannot collect, in this order: the distribution's policy, a missing sensor, the
     * backing service, then the access the participant must grant; [CollectionCapability.Ready] when there is none.
     */
    public fun resolve(
        moduleId: AndroidCollectionSource,
        environment: CapabilityEnvironment,
        copy: CopyResolver = ENGLISH_CAPABILITY,
    ): CollectionCapability {
        val sensorType = moduleId.sensorType
        val missingRuntime = ModulePermissions.runtimePermissionsFor(listOf(moduleId), environment.sdkInt)
            .filterNot(environment.grantedRuntimePermissions::contains)
        return when {
            !DistributionModulePolicy.supports(environment.distribution, moduleId, environment.restrictedCollectorsCompiledIn) ->
                CollectionCapability.PolicyDisabled(
                    if (environment.distribution.minimalPublic) copy.text(R.string.cap_not_in_play, moduleId.id)
                    else copy.text(R.string.cap_optional_not_included),
                )
            sensorType != null && sensorType !in environment.availableSensors ->
                CollectionCapability.UnsupportedDevice(copy.text(R.string.cap_sensor_unavailable, sensorLabel(sensorType)))
            else -> serviceCapability(moduleId, environment, copy) ?: when {
                moduleId in usageModules && !environment.usageAccessGranted ->
                    CollectionCapability.UserEnablementRequired(copy.text(R.string.cap_usage_access))
                moduleId in environment.failedCaptureRegistrations ->
                    CollectionCapability.ServiceUnavailable(copy.text(R.string.cap_capture_retry))
                missingRuntime.isNotEmpty() -> CollectionCapability.PermissionRequired(copy.text(R.string.cap_device_permission))
                ModulePermissions.needsKind(listOf(moduleId), PermissionKind.NOTIFICATION_LISTENER) &&
                    !environment.notificationListenerEnabled ->
                    CollectionCapability.UserEnablementRequired(copy.text(R.string.cap_notification_access))
                ModulePermissions.needsKind(listOf(moduleId), PermissionKind.ACCESSIBILITY) && !environment.accessibilityEnabled ->
                    CollectionCapability.UserEnablementRequired(copy.text(R.string.cap_accessibility))
                else -> CollectionCapability.Ready
            }
        }
    }

    public fun resolveAll(
        moduleIds: Collection<AndroidCollectionSource>,
        environment: CapabilityEnvironment,
        copy: CopyResolver = ENGLISH_CAPABILITY,
    ): Map<AndroidCollectionSource, CollectionCapability> = moduleIds.associateWith {
        resolve(it, environment, copy).let { capability ->
            if (capability.canCollectNow) localIdentification(it, environment, copy) ?: capability else capability
        }
    }

    /**
     * User identification also needs the participant's own Identify device user switch and a prompt Android will show;
     * without them the unlock monitor does not run (DeviceUnlockMonitoringService), so Data Sharing must not say
     * "collecting".
     */
    private fun localIdentification(
        moduleId: AndroidCollectionSource,
        environment: CapabilityEnvironment,
        copy: CopyResolver,
    ): CollectionCapability? = when {
        moduleId != AndroidCollectionSource.USER_IDENTIFICATION -> null
        environment.identifyDeviceUser == IdentifyDeviceUser.NOT_SHARED ->
            CollectionCapability.PolicyDisabled(copy.text(R.string.cap_identify_unshared))
        environment.identifyDeviceUser == IdentifyDeviceUser.OFF ->
            CollectionCapability.UserEnablementRequired(copy.text(R.string.cap_identify_off))
        environment.identifyDeviceUser == IdentifyDeviceUser.NOTIFICATIONS_BLOCKED ->
            CollectionCapability.PermissionRequired(copy.text(R.string.cap_identify_paused))
        else -> null
    }

    private fun moduleLabel(moduleId: AndroidCollectionSource, copy: CopyResolver): String = when (moduleId) {
        AndroidCollectionSource.SLEEP_SEGMENTS -> copy(R.string.cap_sleep_collection, emptyArray())
        AndroidCollectionSource.ACTIVITY_RECOGNITION -> copy(R.string.cap_activity_recognition, emptyArray())
        else -> moduleId.id
    }

    private fun sensorLabel(sensorType: AndroidSensorType): String = sensorType.name
        .replace(Regex("([a-z])([A-Z])"), "$1 $2")
        .replaceFirstChar(Char::uppercase)
}
