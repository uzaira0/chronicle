package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.CollectionCadence
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.capability.DistributionChannel
import com.openlattice.chronicle.collection.capability.DistributionModulePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import com.openlattice.chronicle.collection.settings.effectiveSources
import com.openlattice.chronicle.collection.settings.androidSettings

class SupportedCollectionPolicyTest {
    private fun minimalPlaySetting(
        enabled: Map<AndroidCollectionSource, AndroidSourceSetting>,
    ): AndroidCollectionSettings = androidSettings(
        sources = AndroidCollectionSource.entries
            .filter { it.active }
            .associateWith { AndroidSourceSetting(enabled = false) }
            .plus(AndroidCollectionSource.UPLOAD_DIAGNOSTICS to AndroidSourceSetting(enabled = true))
            .plus(enabled),
    )

    @Test
    fun releaseDefaultsAreAccepted() {
        requireSupportedCollectionPolicies(
            minimalPlaySetting(
                enabled = mapOf(
                    AndroidCollectionSource.USAGE_EVENTS to AndroidSourceSetting(enabled = true),
                    AndroidCollectionSource.USER_IDENTIFICATION to AndroidSourceSetting(enabled = true),
                ),
            ),
        )
        requireSupportedCollectionPolicies(
            minimalPlaySetting(
                enabled = mapOf(
                    AndroidCollectionSource.CONNECTIVITY to AndroidSourceSetting(
                        enabled = true,
                        collectionCadence = CollectionCadence(intervalSeconds = 1_800),
                    ),
                ),
            ),
        )
    }

    @Test
    fun buildAvailabilityDoesNotInvalidateARevision() {
        val unsupported = AndroidCollectionSource.entries.firstOrNull {
            it.active && !DistributionModulePolicy.supports(
                DistributionChannel.current(), it,
            )
        }
        assumeTrue(unsupported != null)
        val result = runCatching {
            requireSupportedCollectionPolicies(
                minimalPlaySetting(enabled = mapOf(unsupported!! to AndroidSourceSetting(enabled = true))),
            )
        }
        result.getOrThrow()
    }

    @Test
    fun diagnosticsCanBeDisabledOptionalOrRequired() {
        val source = AndroidCollectionSource.UPLOAD_DIAGNOSTICS
        assertTrue(source.consentGated)
        for (setting in listOf(AndroidSourceSetting(false), AndroidSourceSetting(true), AndroidSourceSetting(true, required = true))) {
            requireSupportedCollectionPolicies(minimalPlaySetting(mapOf(source to setting)))
        }
    }

    @Test
    fun amazonReleaseReportsEnabledSourcesOutsideItsRegistryUnavailable() {
        assumeTrue(DistributionChannel.current() == DistributionChannel.AMAZON)
        val supported = setOf(
            AndroidCollectionSource.USAGE_EVENTS,
            AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS,
            AndroidCollectionSource.DEVICE_LIFECYCLE,
            AndroidCollectionSource.USER_IDENTIFICATION,
            AndroidCollectionSource.UPLOAD_DIAGNOSTICS,
            // Questionnaire reminders run in the Amazon build without exact alarms (contract 7a60ce6).
            AndroidCollectionSource.QUESTIONNAIRE,
            AndroidCollectionSource.BATTERY,
            AndroidCollectionSource.CONNECTIVITY,
            AndroidCollectionSource.DEVICE_SETTINGS,
            AndroidCollectionSource.NOTIFICATIONS,
        )
        assertEquals(supported, AndroidCollectionSource.activeSources.filter(DistributionModulePolicy::supports).toSet())
        (AndroidCollectionSource.activeSources - supported).forEach { source ->
            val settings = minimalPlaySetting(mapOf(source to AndroidSourceSetting(enabled = true)))
            requireSupportedCollectionPolicies(settings)
            assertEquals(mapOf(source to false), unavailableCollectionSources(settings, DistributionModulePolicy::supports))
        }
    }

    /**
     * A cadence on a source whose ontology options take none is a field that source does not accept: the reader drops
     * it (the server never stores one), and the source runs as it always does.
     */
    @Test
    fun aCadenceOnASourceThatTakesNoneIsDropped() {
        listOf(
            AndroidSourceSetting(enabled = true, collectionCadence = CollectionCadence(intervalSeconds = 60)),
            AndroidSourceSetting(enabled = true, collectionCadence = CollectionCadence(intervalSeconds = 900, jitterSeconds = 5)),
        ).forEach { setting ->
            val settings = minimalPlaySetting(enabled = mapOf(AndroidCollectionSource.USAGE_EVENTS to setting))
            requireSupportedCollectionPolicies(settings)
            assertEquals(null, settings.effectiveSources().getValue(AndroidCollectionSource.USAGE_EVENTS).collectionCadence)
        }
    }

    /** The study gives battery (a fixed-interval collector) a jittered cadence: refused before consent is asked. */
    @Test
    fun aJitteredCadenceOnAnIntervalCollectorIsRejectedBeforeConsent() {
        val result = runCatching {
            requireSupportedCollectionPolicies(
                minimalPlaySetting(
                    enabled = mapOf(AndroidCollectionSource.BATTERY to AndroidSourceSetting(
                        enabled = true,
                        collectionCadence = CollectionCadence(intervalSeconds = 1_800, jitterSeconds = 30),
                    )),
                ),
            )
        }
        assertEquals("android_battery uses unsupported collection-cadence jitter", result.exceptionOrNull()?.message)
    }

}
