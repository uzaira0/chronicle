package com.openlattice.chronicle.services.upload

import java.math.BigInteger

/**
 * A server release name in the order the self-host updater gives it (`selfhost/chronicle_ops/update.py` `version_key`,
 * `release.py` `parse_version`): three dot-separated numbers without leading zeros, an optional `-prerelease` that
 * sorts before its release, and `+build` text that does not count; one leading `v` is dropped. A name that does not
 * parse has no place in the order, so it can never hold an upload.
 */
internal class ServerReleaseName private constructor(
    private val numbers: List<BigInteger>,
    /** Numeric and text identifiers of the prerelease; null for a release. */
    private val prerelease: List<Any>?,
) : Comparable<ServerReleaseName> {
    override fun compareTo(other: ServerReleaseName): Int {
        numbers.indices.forEach { index ->
            val order = numbers[index].compareTo(other.numbers[index])
            if (order != 0) return order
        }
        val mine = prerelease
        val theirs = other.prerelease
        if (mine == null || theirs == null) return (if (mine == null) 1 else 0) - (if (theirs == null) 1 else 0)
        for (index in 0 until minOf(mine.size, theirs.size)) {
            val a = mine[index]
            val b = theirs[index]
            val order = when {
                a is BigInteger && b is BigInteger -> a.compareTo(b)
                a is BigInteger -> -1
                b is BigInteger -> 1
                else -> (a as String).compareTo(b as String)
            }
            if (order != 0) return order
        }
        return mine.size.compareTo(theirs.size)
    }

    companion object {
        private const val NUMBER = "(0|[1-9][0-9]*)"
        private const val IDENTIFIERS = "([0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)"
        private val PATTERN = Regex("$NUMBER\\.$NUMBER\\.$NUMBER(?:-$IDENTIFIERS)?(?:\\+$IDENTIFIERS)?")
        private const val PRERELEASE_GROUP = 4

        fun parse(name: String?): ServerReleaseName? {
            val match = PATTERN.matchEntire((name ?: return null).removePrefix("v")) ?: return null
            val prerelease = match.groups[PRERELEASE_GROUP]?.value?.split('.')?.map { part ->
                if (part.all { it in '0'..'9' }) {
                    if (part.length > 1 && part.startsWith('0')) return null
                    BigInteger(part)
                } else part
            }
            return ServerReleaseName((1 until PRERELEASE_GROUP).map { BigInteger(match.groupValues[it]) }, prerelease)
        }
    }
}
