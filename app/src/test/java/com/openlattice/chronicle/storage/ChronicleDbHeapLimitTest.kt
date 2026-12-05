package com.openlattice.chronicle.storage

import android.app.Application
import android.database.sqlite.SQLiteException
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The version-1 rebuild must not keep a statement journal proportional to the old table in memory: Android 94 empties
 * the source in 1000-row batches before DROP. Robolectric's native SQLite, its default mode and the only one it has on
 * Apple silicon (the sqlite4java legacy mode ships no macOS arm64 library), enforces `PRAGMA hard_heap_limit` on every
 * SQLite allocation. The rebuild has to finish under a limit that the unbatched DROP exceeds.
 *
 * The pragma can only lower the limit, and it holds until that SQLite is unloaded. Robolectric loads a native SQLite
 * per sandbox, and the extra instrumented package on the measured test gives it a sandbox of its own. The second test
 * runs after it in the shared sandbox and fails if the limit reached that SQLite.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ChronicleDbHeapLimitTest {
    @get:Rule val migrations = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), ChronicleDb::class.java)
    private val rows = 100_000
    private val limit = 8L * 1024 * 1024

    @Test @Config(instrumentedPackages = [OWN_SANDBOX])
    fun aLargeVersion1RebuildFitsUnderASQLiteHeapLimit() {
        migrations.createDatabase("version-1-heap", 1).use { db ->
            assertEquals("this sandbox's SQLite must start without a heap limit", 0L, heapLimit(db))
            // One connection, so the settings below apply to the connection the migration runs on.
            db.disableWriteAheadLogging()
            db.execSQL("PRAGMA cache_size=-2048")
            db.execSQL("PRAGMA temp_store=MEMORY")
            db.query("PRAGMA secure_delete=ON").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
            db.query("PRAGMA journal_mode=WAL").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("wal", cursor.getString(0))
            }
            seedVersion1Queue(db, rows, ByteArray(256) { it.toByte() })
            db.query("PRAGMA hard_heap_limit=$limit").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("this SQLite must support a hard heap limit", limit, cursor.getLong(0))
            }
            assertThrows("native SQLite must refuse an allocation past the heap limit", SQLiteException::class.java) {
                db.query("SELECT length(randomblob(${4 * limit}))").use { it.moveToFirst() }
            }
            db.beginTransaction()
            val failure = try {
                db.query("PRAGMA temp_store").use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals("the migration connection must keep its statement journal in memory", 2, cursor.getInt(0))
                }
                ChronicleDb.ALL_MIGRATIONS.first().migrate(db)
                null
            } catch (e: SQLiteException) { e }
            // Out of memory, SQLite has already rolled the transaction back; report that rather than the failed ROLLBACK.
            if (failure != null) throw AssertionError("the version-1 rebuild must finish under a $limit-byte SQLite heap", failure)
            db.endTransaction()
            // A process lost before the outer upgrade commits must still have the complete version-1 evidence.
            db.query("SELECT COUNT(*), COUNT(heldVersion) FROM upload_queue_evidence").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(rows, cursor.getInt(0))
                assertEquals(rows, cursor.getInt(1))
            }
        }
    }

    @Test fun theHeapLimitStaysInTheMeasuredSandbox() {
        migrations.createDatabase("shared-sandbox", 1).use { db ->
            assertEquals("the measured test's heap limit must not reach the shared sandbox", 0L, heapLimit(db))
        }
    }

    private fun heapLimit(db: SupportSQLiteDatabase): Long =
        db.query("PRAGMA hard_heap_limit").use { cursor -> assertTrue(cursor.moveToFirst()); cursor.getLong(0) }

    companion object {
        /** No classes live here: naming it only changes the sandbox key, so the measured test gets its own SQLite. */
        const val OWN_SANDBOX = "com.openlattice.chronicle.storage.heaplimitsandbox"
    }
}
