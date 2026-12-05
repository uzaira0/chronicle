package com.openlattice.chronicle.collection.settings

import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.CollectionSettings

/** The android projection a study serves at `GET .../settings/collection/android`, with [sources] as its entries. */
fun androidSettings(
    sources: Map<AndroidCollectionSource, AndroidSourceSetting> = emptyMap(),
    settingsVersion: Int = CollectionSettings.INITIAL_SETTINGS_VERSION,
): AndroidCollectionSettings = AndroidCollectionSettings(CollectionSettings.CURRENT_VERSION, settingsVersion, sources)

/** [source]'s entry as the source runs it ([AndroidSourceSetting.effectiveFor]), on or off as given. */
fun sourceSetting(
    source: AndroidCollectionSource,
    enabled: Boolean = source.defaultEnabled,
    required: Boolean = false,
): AndroidSourceSetting = AndroidSourceSetting(enabled = enabled, required = required).effectiveFor(source)
