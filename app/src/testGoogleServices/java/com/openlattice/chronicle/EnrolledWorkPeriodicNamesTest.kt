package com.openlattice.chronicle

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EnrolledWorkPeriodicNamesTest {
    @Test fun everyPeriodicEnqueueIsOwnedByEnrolledWork() {
        val androidRoot = generateSequence(File(".").canonicalFile) { it.parentFile }
            .first { File(it, "app/src/main/AndroidManifest.xml").isFile }
        val flavor = BuildConfig.DISTRIBUTION_CHANNEL.lowercase()
        val otherFlavors = setOf("amazon", "open", "research") - flavor
        val appRoots = File(androidRoot, "app/src").listFiles().orEmpty().filter { root ->
            !root.name.startsWith("test") && !root.name.startsWith("androidTest") &&
                otherFlavors.none { root.name.startsWith(it) }
        }
        val roots = appRoots +
            androidRoot.listFiles().orEmpty().filter { it.name.startsWith("collection-") }.map { File(it, "src/main") } +
            if (flavor == "open") listOf(File(androidRoot, "app/src/amazon/java/com/openlattice/chronicle/services/sync"))
            else emptyList()
        val sources = roots.filter(File::isDirectory).flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }.toList()
        }.associateWith(File::readText)
        // shortcut: resolves literals and Kotlin constants, extend resolution if a name is computed.
        val constant = Regex("""\bconst\s+val\s+(\w+)\s*=\s*"([^"\r\n]+)"""")
        val constants = sources.values.flatMap { constant.findAll(it).toList() }
            .groupBy({ it.groupValues[1] }, { it.groupValues[2] })
        val enqueue = Regex("""\benqueueUniquePeriodicWork\s*\(\s*(?:uniqueWorkName\s*=\s*)?([^,]+),""")
        val quoted = Regex(""""([^"\r\n]+)"""")
        val owned = EnrolledWork.uniqueWorkNames()
        val calls = sources.flatMap { (file, source) ->
            enqueue.findAll(source).map { match ->
                val argument = match.groupValues[1].trim()
                val symbol = argument.substringAfterLast('.')
                val value = quoted.matchEntire(argument)?.groupValues?.get(1)
                    ?: constant.findAll(source).singleOrNull { it.groupValues[1] == symbol }?.groupValues?.get(2)
                    ?: constants[symbol]?.distinct()?.singleOrNull()
                "$argument ($value) in ${file.relativeTo(androidRoot)}" to value
            }.toList()
        }
        assertTrue("No app periodic enqueues found", calls.any { it.second == "chronicle_sync" })
        val missing = calls.filter { (_, name) -> name !in owned }.map { it.first }.sorted()
        assertEquals("Periodic enqueues missing from EnrolledWork.uniqueWorkNames()", emptyList<String>(), missing)
    }
}
