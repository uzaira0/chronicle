package com.openlattice.chronicle.collection

import androidx.work.ExistingWorkPolicy
import androidx.work.Operation
import androidx.annotation.CheckResult
import android.content.Context
import androidx.activity.result.contract.ActivityResultContract
import com.openlattice.chronicle.storage.ChronicleDb

/** Amazon does not ship the restricted hardware sensor runtime. */
internal object DistributionRestrictedRuntime {
    val sensorSettingsWorkNames: Set<String> = emptySet()
    @CheckResult
    fun tryStartHardwareSensors(context: Context): Boolean = false
    fun stopHardwareSensors(context: Context): Unit = Unit
    fun hardwareSensorsRunning(context: Context): Boolean = false
    fun enqueueSensorSettingsRefresh(context: Context, policy: ExistingWorkPolicy): Operation? = null
    fun scheduleSensorSettingsRefresh(context: Context): Unit = Unit
    val directBootDrainWorkName: String? = null
    fun drainDirectBootSamples(context: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP): Operation? = null
    fun retireDirectBootSensors(context: Context, sensorTypes: Set<String>): Unit = Unit
    fun uploadSensors(context: Context, db: ChronicleDb, stopped: () -> Boolean, onFailure: (Exception) -> Unit): Int = 0
}

internal object DistributionActivityHealth {
    fun eraseActivityRegistration(context: Context, module: AndroidCollectionSource) =
        UnlinkedActivityHealth.eraseActivityRegistration(context, module)

    @Suppress("UNUSED_PARAMETER")
    fun retireStoredActivityRegistration(context: Context, storedId: String, module: AndroidCollectionSource) =
        UnlinkedActivityHealth.forgetStoredActivityRegistration(context, storedId)

    fun eraseHealthSource(context: Context) = UnlinkedActivityHealth.eraseHealthSource(context)

    fun activityRecognitionAvailable(context: Context): Boolean = false
    fun unregisterActivityRecognition(context: Context): Unit = Unit
    fun healthConnectAvailable(context: Context): Boolean = false
    fun healthConnectGranted(context: Context): Boolean = false
    fun healthPermissionsToRequest(
        context: Context,
        configured: Set<HealthConnectRecordType>,
    ): Set<String> = emptySet()

    fun healthPermissionContract(): ActivityResultContract<Set<String>, Set<String>> =
        UnlinkedActivityHealth.permissionContract
}
