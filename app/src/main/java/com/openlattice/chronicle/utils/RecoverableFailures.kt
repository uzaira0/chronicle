package com.openlattice.chronicle.utils

import android.database.SQLException
import com.openlattice.chronicle.serialization.ChronicleCallException
import com.squareup.moshi.JsonDataException
import java.io.IOException
import java.io.UncheckedIOException
import java.lang.reflect.UndeclaredThrowableException
import java.time.format.DateTimeParseException
import java.util.concurrent.RejectedExecutionException
import retrofit2.HttpException

/**
 * Runs [block] and returns [onFailure] of any failure a local step raises:
 * - [IllegalStateException]: Room on a closed or misused database, `check`/`error`, and the store's own
 *   `LocalStoreRecoveryRequiredException`, `SecurePreferencesUnavailableException` and coroutine cancellation;
 * - [IllegalArgumentException]: `require`, rejected platform arguments and unparseable identifiers;
 * - [ClassCastException]: a stored preference has the wrong type for its getter;
 * - [SQLException]: SQLite errors (full disk, corruption, locks) raised through Room;
 * - [IOException]: file and stream errors;
 * - [SecurityException]: platform calls refused for a missing permission or a restricted state;
 * - [RejectedExecutionException]: an executor that has already shut down.
 * Any other exception is a programming error and propagates.
 */
inline fun <T> recoverLocalFailure(block: () -> T, onFailure: (Exception) -> T): T =
    try {
        block()
    } catch (e: IllegalStateException) {
        onFailure(e)
    } catch (e: IllegalArgumentException) {
        onFailure(e)
    } catch (e: ClassCastException) {
        onFailure(e)
    } catch (e: SQLException) {
        onFailure(e)
    } catch (e: IOException) {
        onFailure(e)
    } catch (e: SecurityException) {
        onFailure(e)
    } catch (e: RejectedExecutionException) {
        onFailure(e)
    }

/**
 * [recoverLocalFailure] for a step that also calls the Chronicle server through the app's Retrofit APIs, which add:
 * - [ChronicleCallException] or [HttpException]: an HTTP error status or an empty body where a value was expected;
 * - [UncheckedIOException]: the transport failure the call adapter wraps;
 * - [UndeclaredThrowableException]: only when the API proxy wraps an [IOException] directly;
 * - [DateTimeParseException]: an unreadable day or capture time in a queued release report;
 * - [JsonDataException]: a response body that does not match its model.
 */
inline fun <T> recoverCallFailure(block: () -> T, onFailure: (Exception) -> T): T {
    // Keep the caller's failure handler outside the catches so an error in it cannot trigger a second attempt.
    val failure = try {
        recoverLocalFailure({ return block() }) { it }
    } catch (e: DateTimeParseException) {
        e
    } catch (e: ChronicleCallException) {
        e
    } catch (e: HttpException) {
        e
    } catch (e: UncheckedIOException) {
        e
    } catch (e: UndeclaredThrowableException) {
        if (e.cause !is IOException) throw e
        e
    } catch (e: JsonDataException) {
        e
    }
    return onFailure(failure)
}
