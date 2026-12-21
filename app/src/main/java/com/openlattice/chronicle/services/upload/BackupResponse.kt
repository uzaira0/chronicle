package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.base.OK
import com.openlattice.chronicle.collection.AndroidCollectionAcknowledgment
import com.openlattice.chronicle.security.ResponseSizeLimitInterceptor
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonReader
import java.io.IOException
import java.security.MessageDigest
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.Response

internal enum class Restoration { PRESENTED, RETRY }

/** One synchronous exchange. Split requests each have their own WAL mark. */
internal data class BackupResponse(
    val lineage: String?, val accepted: String?, val boundary: String?, val release: Boolean?, val protobuf: Boolean = false,
) {
    companion object {
        private class Exchange(val version: Int? = null, val sequence: Long? = null, val restore: Boolean = false) {
            var failureHeaders: Headers? = null
            var verified = false
            var retryReceiptSha256: String? = null
            var response: BackupResponse? = null
            var receipt: String? = null
        }
        private val exchange = ThreadLocal<Exchange>()
        val interceptor = Interceptor { chain ->
            val response = chain.proceed(chain.request())
            val active = exchange.get()
            if (!response.isSuccessful) active?.failureHeaders = response.headers
            if (response.isSuccessful && active != null) {
                active.response = parse(response.headers)
                // Retrofit still decodes the shared OK model, including its legacy msg field.
                if (active.version != null && active.sequence != null) {
                    val failure = verifyReceipt(response, active)
                    if (failure != null) {
                        response.close()
                        throw IOException("Invalid collection decision receipt")
                    }
                }
            }
            response
        }

        fun <T> read(onFailureHeaders: (Headers) -> Unit = {}, call: () -> T): Pair<T, BackupResponse?> {
            val active = Exchange()
            exchange.set(active)
            return try { call() to active.response } finally {
                exchange.remove()
                active.failureHeaders?.let(onFailureHeaders)
            }
        }

        fun readDecision(decision: AndroidCollectionAcknowledgment, call: () -> OK): Pair<String?, BackupResponse?> {
            val active = Exchange(decision.settingsVersion, decision.decisionSeq)
            exchange.set(active)
            return try {
                checkNotNull(call())
                active.receipt to active.response
            } finally {
                exchange.remove()
            }
        }

        fun readRestoration(version: Int, sequence: Long, receipt: String, call: () -> OK): Restoration? {
            val active = Exchange(version, sequence, restore = true)
            exchange.set(active)
            return try {
                checkNotNull(call())
                if (!active.verified) return null
                val authorization = active.retryReceiptSha256 ?: return Restoration.PRESENTED
                val expected = MessageDigest.getInstance("SHA-256").digest(receipt.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                require(authorization == expected)
                Restoration.RETRY
            } finally {
                exchange.remove()
            }
        }

        private val restored = Regex("Restored collection acknowledgment [0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

        /** Returns why the receipt was rejected, or null once [Exchange.verified] is set. */
        private fun verifyReceipt(response: Response, active: Exchange): Exception? = try {
            response.peekBody(ResponseSizeLimitInterceptor.MAX_RESPONSE_BYTES).use {
                require(!active.restore || response.code == 200)
                active.receipt = ReceiptReader(JsonReader.of(it.source()), active).read()
                active.verified = true
            }
            null
        } catch (failure: IOException) {
            failure
        } catch (failure: JsonDataException) {
            failure
        } catch (failure: IllegalArgumentException) {
            failure
        } catch (failure: IllegalStateException) {
            failure
        }

        private class ReceiptReader(private val reader: JsonReader, private val decision: Exchange) {
            private var token: String? = null
            private var message = false
            private val fields = mutableSetOf<String>()

            fun read(): String? {
                reader.beginObject()
                while (reader.hasNext()) {
                    readField(reader.nextName())
                }
                reader.endObject()
                require(message && reader.peek() == JsonReader.Token.END_DOCUMENT)
                require(if (decision.restore) fields.size == 2 else fields.isEmpty() || fields.size == 3)
                return token
            }

            private fun readField(field: String) {
                when (field) {
                    "msg" -> readMessage()
                    "settingsVersion", "decisionSeq" -> readDecisionNumber(field)
                    "retryReceiptSha256" -> {
                        require(decision.restore && decision.retryReceiptSha256 == null && reader.peek() == JsonReader.Token.STRING)
                        decision.retryReceiptSha256 = reader.nextString()
                    }
                    "receipt" -> {
                        require(!decision.restore && fields.add(field) && reader.peek() == JsonReader.Token.STRING)
                        token = reader.nextString().also(::requireReceiptToken)
                    }
                    else -> reader.skipValue()
                }
            }

            private fun readMessage() {
                require(!message && reader.peek() == JsonReader.Token.STRING)
                val text = reader.nextString()
                require(if (decision.restore) restored.matches(text) else text.isNotBlank())
                message = true
            }

            private fun readDecisionNumber(field: String) {
                require(fields.add(field) && reader.peek() == JsonReader.Token.NUMBER)
                val expected = if (field == "settingsVersion") decision.version?.toLong() else decision.sequence
                require(expected != null && expected > 0 && reader.nextString() == expected.toString())
            }
        }

        private fun requireReceiptToken(token: String) {
            require(token.length in 41..(ResponseSizeLimitInterceptor.MAX_RESPONSE_BYTES.toInt() - 1024))
            require(token.startsWith("v1.") && (token.length - 3) % 4 != 1)
            // Reject nonzero trailing pad bits just as the server does.
            when ((token.length - 3) % 4) {
                2 -> require(token.last() in "AQgw")
                3 -> require(token.last() in "AEIMQUYcgkosw048")
            }
            for (i in 3 until token.length) {
                require(token[i].isBase64Url())
            }
        }

        private fun Char.isBase64Url() = this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' || this == '_' || this == '-'

        private val lsn = Regex("[0-9a-fA-F]{1,8}/[0-9a-fA-F]{1,8}")

        // Fixed width lets SQLite compare unsigned WAL positions lexically.
        private fun mark(text: String?): String? = text?.takeIf(lsn::matches)?.split('/')
            ?.joinToString("/") { it.uppercase().padStart(8, '0') }

        fun parse(headers: Headers): BackupResponse? {
            fun field(name: String) = headers.values("X-Chronicle-$name").singleOrNull()
            val fields = listOf("System-ID", "Timeline", "Accepted-LSN", "Backed-Up-Through", "Phone-Hold", "Sensor-Upload")
            if (fields.none { headers["X-Chronicle-$it"] != null }) return null
            val system = field("System-ID")?.toULongOrNull()?.takeIf { it > 0uL }
            val timeline = field("Timeline")?.toUIntOrNull()?.takeIf { it > 0u }
            val lineage = if (system != null && timeline != null) "$system:$timeline" else null
            val release = when (field("Phone-Hold")) {
                "accepted" -> true
                "covered" -> false
                else -> null
            }
            // Zero is a valid coverage floor, but cannot acknowledge an upload.
            val accepted = mark(field("Accepted-LSN"))?.takeUnless { it == "00000000/00000000" }
            return BackupResponse(lineage, accepted, mark(field("Backed-Up-Through")), release,
                field("Sensor-Upload") == "protobuf")
        }
    }
}
