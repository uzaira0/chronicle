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
import com.openlattice.chronicle.collection.settings.effectiveEnabledSources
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
    fun unsupportedEnabledModuleIsReportedAsAStudySetupProblem() {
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
        assertTrue(result.exceptionOrNull() is UnsupportedStudyModulesException)
    }

    @Test
    fun publicReleaseRejectsDisabledMandatoryUploadDiagnostics() {
        assumeTrue(DistributionChannel.current().minimalPublic)
        val result = runCatching {
            requireSupportedCollectionPolicies(
                minimalPlaySetting(
                    enabled = mapOf(
                        AndroidCollectionSource.UPLOAD_DIAGNOSTICS to AndroidSourceSetting(enabled = false),
                    ),
                ),
            )
        }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun amazonReleaseRejectsEveryModuleOutsideUsageBasicTelemetryAndUnlockIdentification() {
        assumeTrue(DistributionChannel.current() == DistributionChannel.AMAZON)
        val supported = setOf(
            AndroidCollectionSource.USAGE_EVENTS,
            AndroidCollectionSource.USAGE_EVENTS_ACTIVITY_CLASS,
            AndroidCollectionSource.DEVICE_LIFECYCLE,
            AndroidCollectionSource.USER_IDENTIFICATION,
            AndroidCollectionSource.UPLOAD_DIAGNOSTICS,
            AndroidCollectionSource.BATTERY,
            AndroidCollectionSource.CONNECTIVITY,
            AndroidCollectionSource.APP_NETWORK_USAGE,
            AndroidCollectionSource.DEVICE_SETTINGS,
        )
        val forbidden = AndroidCollectionSource.entries.filter { it.active && it !in supported }

        forbidden.forEach { moduleId ->
            val result = runCatching {
                requireSupportedCollectionPolicies(
                    minimalPlaySetting(
                        enabled = mapOf(moduleId to AndroidSourceSetting(enabled = true)),
                    ),
                )
            }
            assertTrue(
                "Play accepted unsupported module ${moduleId.id}",
                result.exceptionOrNull() is IllegalArgumentException,
            )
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

    /** A recovered pending enrollment lists usage as "not on this device": only device-dependent sources can be. */
    @Test
    fun onlyDeviceDependentSourcesCanBeUnavailableInAnEnrollment() {
        val settings = minimalPlaySetting(enabled = mapOf(AndroidCollectionSource.USAGE_EVENTS to AndroidSourceSetting(enabled = true)))
        val result = runCatching {
            validateEnrollmentModulePartition(settings, settings.effectiveEnabledSources() - AndroidCollectionSource.USAGE_EVENTS,
                emptySet(), setOf(AndroidCollectionSource.USAGE_EVENTS))
        }
        assertEquals("Only a device-dependent source may be unavailable on the ${DistributionChannel.current().flavour.name} build",
            result.exceptionOrNull()?.message)
    }
}
