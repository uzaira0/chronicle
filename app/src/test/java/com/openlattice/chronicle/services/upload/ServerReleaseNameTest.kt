package com.openlattice.chronicle.services.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Server release names are ordered as the self-host updater orders them (`selfhost/chronicle_ops/update.py`
 * `version_key`, `release.py` `parse_version`); the server and the iOS app use the same vectors.
 */
class ServerReleaseNameTest {
    private fun compare(a: String, b: String) =
        Integer.signum(checkNotNull(ServerReleaseName.parse(a)).compareTo(checkNotNull(ServerReleaseName.parse(b))))

    @Test fun releasesCompareNumberByNumber() {
        val ascending = listOf("2026.9.30", "2026.10.1", "2026.11.2", "2026.12.7", "2026.12.12", "2026.12.19", "2027.1.2")
        for (i in ascending.indices) for (j in ascending.indices) {
            assertEquals("${ascending[i]} against ${ascending[j]}", i.compareTo(j), compare(ascending[i], ascending[j]))
        }
    }

    @Test fun oneLeadingVAndBuildTextDoNotChangeTheOrder() {
        assertEquals(0, compare("v2026.12.7", "2026.12.7"))
        assertEquals(0, compare("2026.12.7+build.5", "2026.12.7"))
        assertNull(ServerReleaseName.parse("vv2026.12.7"))
    }

    @Test fun aPrereleaseSortsBeforeItsReleaseAndByItsIdentifiers() {
        val ascending = listOf("2026.12.19-1", "2026.12.19-2", "2026.12.19-10", "2026.12.19-alpha", "2026.12.19-rc.1",
            "2026.12.19-rc.2", "2026.12.19-rc.10", "2026.12.19-rc.10.a", "2026.12.19")
        for (i in ascending.indices) for (j in ascending.indices) {
            assertEquals("${ascending[i]} against ${ascending[j]}", i.compareTo(j), compare(ascending[i], ascending[j]))
        }
    }

    @Test fun namesTheUpdaterRefusesHaveNoOrder() {
        for (name in listOf("", " ", "2026.12", "2026.12.7.1", "2026.012.7", "2026.12.07", "2026.12.x", "main", "unknown",
            "2026.12.7-", "2026.12.7-rc..1", "2026.12.7-01", "2026.12.7 ", "-1.2.3")) {
            assertNull(name, ServerReleaseName.parse(name))
        }
        assertNull(ServerReleaseName.parse(null))
    }

    @Test fun onlyAServerReleaseThatParsesAndIsOlderHoldsUploads() {
        assertTrue(ServerRelease.olderThanFloor("2026.12.7", "2026.12.19"))
        assertTrue(ServerRelease.olderThanFloor("2026.12.19-rc.1", "2026.12.19"))
        assertFalse(ServerRelease.olderThanFloor("2026.12.19", "2026.12.19"))
        assertFalse(ServerRelease.olderThanFloor("2027.1.2", "2026.12.19"))
        // A server that names no release (a source build, a test stack) or an unreadable one is never held.
        assertFalse(ServerRelease.olderThanFloor(null, "2026.12.19"))
        assertFalse(ServerRelease.olderThanFloor("dev", "2026.12.19"))
        assertFalse(ServerRelease.olderThanFloor("2026.12.7", "not-a-release"))
    }
}
