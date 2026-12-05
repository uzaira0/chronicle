package com.openlattice.chronicle.collection.settings

import android.util.Log
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.CollectionPrivacyClass

private const val TAG = "CollectionSettingsResolver"

/**
 * Resolved, validated configuration for one Android collection source.
 *
 * The [setting] is always a valid [AndroidSourceSetting] as [moduleId] runs it (every option the source accepts
 * filled in, every other option dropped); [source] records which tier of the fallback order (design §1B.4) it came
 * from, and [valid] is `false` when the inbound setting was malformed and the source was forced to a safe disabled
 * default.
 */
public data class ResolvedModuleSetting(
    val moduleId: AndroidCollectionSource,
    val setting: AndroidSourceSetting,
    val source: ResolutionSource,
    val valid: Boolean,
) {
    /** Convenience: whether the resolved source is enabled. */
    public val enabled: Boolean get() = setting.enabled

    /** Convenience: whether the study marks the resolved source as required (consent design §4.2). */
    public val required: Boolean get() = setting.required
}

/** Which tier of the fallback order (design §1B.4) produced a [ResolvedModuleSetting]. */
public enum class ResolutionSource {
    /** The study's android collection settings supplied an explicit entry. */
    GENERALIZED,

    /** The settings carried no entry for the source; its ontology default ([AndroidSourceSetting.defaultFor]) is used. */
    SAFE_DEFAULT,

    /** Inbound setting was malformed; source forced to a safe disabled default. */
    INVALID_DISABLED,
}

/** Resolves explicit per-source policies, disabling invalid settings and using the ontology defaults. */
public class CollectionSettingsResolver {

    /**
     * Resolves every active source's setting.
     *
     * @param settings the study's android collection settings (`GET .../settings/collection/android` or the enrollment
     *   manifest's projection), or `null` when none is available.
     * @return one [ResolvedModuleSetting] per [AndroidCollectionSource.activeSources] entry.
     */
    public fun resolveAll(settings: AndroidCollectionSettings?): Map<AndroidCollectionSource, ResolvedModuleSetting> =
        AndroidCollectionSource.activeSources.associateWith { source -> resolve(source, settings) }

    public fun resolve(
        source: AndroidCollectionSource,
        settings: AndroidCollectionSettings?,
    ): ResolvedModuleSetting {
        require(source.active) { "Cannot resolve a setting for reserved source '${source.id}'" }
        settings?.sources?.get(source)?.let { explicit ->
            return validateOrDisable(source, explicit.effectiveFor(source), ResolutionSource.GENERALIZED)
        }
        return ResolvedModuleSetting(source, AndroidSourceSetting.defaultFor(source), ResolutionSource.SAFE_DEFAULT, valid = true)
    }

    /**
     * Validates an inbound source setting. The chronicle-models DTOs validate cadence and sensor rate/duty ranges in
     * their `init`, and [AndroidSourceSetting.effectiveFor] already dropped every option the source does not accept, so
     * a setting that reached this method is structurally sound; this method enforces the source-scoped invariants and,
     * on any failure, forces a safe disabled default rather than propagating an enabled-but-invalid setting.
     */
    private fun validateOrDisable(
        source: AndroidCollectionSource,
        setting: AndroidSourceSetting,
        tier: ResolutionSource,
    ): ResolvedModuleSetting {
        val violation = findViolation(source, setting)
        if (violation != null) {
            Log.w(
                TAG,
                "Invalid setting for source '${source.id}' from $tier ($violation); " +
                    "disabling source — invalid settings never silently enable a source.",
            )
            val disabled = AndroidSourceSetting.defaultFor(source).copy(enabled = false)
            return ResolvedModuleSetting(source, disabled, ResolutionSource.INVALID_DISABLED, valid = false)
        }
        if (setting.enabled && isPrivacySensitive(source)) {
            // An explicit opt-in is allowed; log it so the audit trail shows the flip.
            Log.i(TAG, "Privacy-sensitive source '${source.id}' (${source.privacyClass}) explicitly enabled from $tier.")
        }
        return ResolvedModuleSetting(source, setting, tier, valid = true)
    }

    /**
     * Source-scoped rules the chronicle-models DTOs cannot see (they do not know which source a setting is attached
     * to). Returns a violation string, or `null`.
     */
    private fun findViolation(source: AndroidCollectionSource, setting: AndroidSourceSetting): String? {
        val sensors = setting.sensorPolicy?.sensors
        if (sensors != null && sensors != setOfNotNull(source.sensorType)) {
            return "sensorPolicy.sensors must name exactly this source's sensor"
        }
        if (source == AndroidCollectionSource.HEALTH_CONNECT && setting.enabled &&
            setting.healthConnectRecordTypes.isNullOrEmpty()
        ) {
            return "enabled ${source.id} requires at least one approved record type"
        }
        return null
    }

    private fun isPrivacySensitive(source: AndroidCollectionSource): Boolean =
        source.privacyClass == CollectionPrivacyClass.PHYSICAL_TELEMETRY ||
            source.privacyClass == CollectionPrivacyClass.LOCAL_PARTICIPANT_LABEL
}
