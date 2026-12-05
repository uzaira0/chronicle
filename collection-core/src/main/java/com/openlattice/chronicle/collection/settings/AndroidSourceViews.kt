package com.openlattice.chronicle.collection.settings

import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting

// Read-only views of the generated AndroidCollectionSource and of the android settings projection. Nothing here lists
// a source by hand: every set is computed from the generated enum's annotations.

/** The android_sensor_* sources, in ontology order: each samples one hardware sensor ([AndroidCollectionSource.sensorType]). */
public val SENSOR_SOURCES: Set<AndroidCollectionSource> =
    AndroidCollectionSource.entries.filterTo(LinkedHashSet()) { it.sensorType != null }

/** Whether this source samples a hardware sensor. */
public val AndroidCollectionSource.isSensorSource: Boolean get() = sensorType != null

/**
 * Every active Android source with the setting it runs with, in ontology order: the projection's entry made effective
 * for the source, or the source's ontology default when the projection has no entry for it. Same rule as the server's
 * [AndroidCollectionSection.effectiveSources].
 */
public fun AndroidCollectionSettings.effectiveSources(): Map<AndroidCollectionSource, AndroidSourceSetting> =
    AndroidCollectionSection(sources).effectiveSources()

/** The enabled sources of [effectiveSources], in ontology order. */
public fun AndroidCollectionSettings.effectiveEnabledSources(): Set<AndroidCollectionSource> =
    AndroidCollectionSection(sources).effectiveEnabledSources()

/** Enabled, consent-gated sources the study requires. */
public fun AndroidCollectionSettings.effectiveRequiredSources(): Set<AndroidCollectionSource> =
    AndroidCollectionSection(sources).effectiveRequiredSources()
