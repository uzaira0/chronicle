package com.openlattice.chronicle.collection.state

import com.openlattice.chronicle.storage.CaptureClockEvidence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random

/** Owner ruling 2026-12-01: one owner decides hold versus upload, and it holds exactly what may lie in a window. */
class CaptureHoldOwnerTest {
    /** Generated possible-time intervals against generated windows and stops: kept iff no window or stop can contain it. */
    @Test fun aCaptureIsKeptExactlyWhenItsPossibleTimeOverlapsNoWindow() {
        val random = Random(20261201)
        repeat(5_000) { run ->
            val windows = List(random.nextInt(4)) {
                val start = random.nextInt(1_000).toLong()
                start until start + random.nextInt(200) + 1
            }
            val hardStop = if (random.nextBoolean()) Long.MIN_VALUE else random.nextInt(1_000).toLong()
            val first = random.nextInt(1_200).toLong() - 100
            val possible = first..first + random.nextInt(300)
            val decision = QueueCaptureWindows(windows, hardStop, 0, emptyList(), captureClockEpoch = "current")
                .decide(possible.first, null, CaptureClockEvidence(possible, "current"))
            val overlaps = possible.any { time -> time < hardStop || windows.any { time in it } }
            val inside = possible.last < hardStop || windows.any { possible.first in it && possible.last in it }
            val expected = when {
                inside -> WindowDecision.ERASE
                overlaps -> WindowDecision.HOLD
                else -> WindowDecision.KEEP
            }
            assertEquals("run $run: $possible against $windows, stop $hardStop", expected, decision)
            val uncertain = QueueCaptureWindows(windows, hardStop, 0, emptyList(), captureClockEpoch = "current")
                .decide(possible.first, null, CaptureClockEvidence(possible, "current"), clockKnown = false)
            assertEquals("uncertain run $run", overlaps, uncertain == WindowDecision.HOLD)
        }
    }

    /** Every upload stream runs through QueueUpload, and QueueUpload asks the one owner instead of keeping its own rule. */
    @Test fun everyUploadPathAndEveryWriteAsksTheOneHoldOwner() {
        val sources = sourceFiles()
        assertTrue("no sources scanned from ${File(".").absolutePath}", sources.any { it.name == "QueueUpload.kt" })
        val streams = sources.filter { STREAM.containsMatchIn(it.readText()) }
        assertTrue("no QueueStream implementations found", streams.isNotEmpty())
        streams.forEach { assertTrue("${it.name} implements a QueueStream outside QueueUpload", "QueueUpload(" in it.readText()) }

        val upload = sources.single { it.name == "QueueUpload.kt" }.readText()
        assertTrue("QueueUpload must ask the capture-window owner", "queuedCaptureWindows()" in upload && ".decide(" in upload)
        listOf("queuedBeforeCapture", "serverUpperBoundNow", "toServer(").forEach {
            assertTrue("QueueUpload keeps its own clock rule: $it", it !in upload)
        }
        val gate = sources.single { it.name == "ResearchPersistenceGate.kt" }.readText()
        listOf("clockDisputed", "serverTimeBoundsAt", "liveTimedQueue").forEach {
            assertTrue("ResearchPersistenceGate keeps its own clock rule: $it", it !in gate)
        }
        val holders = sources.filter { HOLD.containsMatchIn(it.readText()) }.map { it.name }.toSet()
        assertEquals("only the owner's callers archive a clock hold", setOf("CaptureWindowQueue.kt", "QueueUpload.kt"), holders)
    }

    private companion object {
        val STREAM = Regex("""(object|\))\s*:\s*QueueStream<""")
        val HOLD = Regex("""reason\s*=\s*AMBIGUOUS_CAPTURE_CLOCK|Quarantined\([^)]*AMBIGUOUS_CAPTURE_CLOCK""")
        val ROOTS = listOf("app/src/main", "app/src/googleServices", "app/src/research", "app/src/open", "app/src/amazon")

        fun sourceFiles(): List<File> {
            var dir: File? = File(".").absoluteFile
            while (dir != null && !File(dir, "app/src/main").isDirectory) dir = dir.parentFile
            val base = dir ?: File("..").absoluteFile
            return ROOTS.map { File(base, it) }.filter { it.isDirectory }
                .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        }
    }
}
