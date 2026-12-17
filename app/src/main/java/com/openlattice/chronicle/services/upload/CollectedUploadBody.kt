package com.openlattice.chronicle.services.upload

import com.openlattice.chronicle.generated.UploadLimits
import com.openlattice.chronicle.serialization.ChronicleJson
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.Types
import java.io.IOException
import java.lang.reflect.Type
import java.util.zip.Deflater
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import okio.ByteString
import okio.DeflaterSink
import okio.ForwardingSink
import okio.buffer

/** Exact bytes of one collected upload; Retrofit sends them without a converter. */
class CollectedUploadBody<T> private constructor(private val bytes: ByteString, private val protobuf: Boolean = false) : RequestBody() {
    internal fun json(): String = bytes.utf8()
    override fun contentType() = if (protobuf) "application/x-protobuf".toMediaType()
        else "application/json; charset=utf-8".toMediaType()
    override fun contentLength(): Long = bytes.size.toLong()
    override fun writeTo(sink: BufferedSink) { sink.write(bytes) }

    companion object {
        // Reserve the proxy's full header allowance for the request line and headers.
        const val PROTOCOL_HEADROOM_BYTES = UploadLimits.REQUEST_HEADER_HEADROOM_BYTES
        const val BODY_BUDGET_BYTES = UploadLimits.MAX_REQUEST_SIZE_BYTES - PROTOCOL_HEADROOM_BYTES

        /**
         * A row batch stays small so a slow mobile link finishes it before a timeout forces a full resend; a larger
         * batch is split by the caller. A single row, which cannot be split, keeps the full [BODY_BUDGET_BYTES]:
         * JSON escaping can grow a 1 MiB queue row past this batch budget.
         */
        const val ROW_BATCH_BUDGET_BYTES = 2L * 1024 * 1024

        internal fun <T> protobuf(bytes: ByteArray): CollectedUploadBody<T> {
            require(bytes.size <= ROW_BATCH_BUDGET_BYTES)
            return CollectedUploadBody(Buffer().write(bytes).readByteString(), protobuf = true)
        }

        /** A JSON array of [rows], or null when it would exceed the batch budget (the request budget for one row). */
        fun <T> encode(rows: List<T>, elementType: Type): CollectedUploadBody<T>? =
            encodeJson(rows, Types.newParameterizedType(List::class.java, elementType),
                if (rows.size == 1) BODY_BUDGET_BYTES else ROW_BATCH_BUDGET_BYTES)

        /** One JSON object, which cannot be split, or null when it would exceed the server's request budget. */
        fun <T : Any> encodeSnapshot(value: T, type: Type): CollectedUploadBody<T>? =
            encodeJson(value, type, BODY_BUDGET_BYTES)

        private fun <T> encodeJson(value: Any, type: Type, budget: Long): CollectedUploadBody<T>? {
            val output = Buffer()
            val sink = object : ForwardingSink(output) {
                private var written = 0L
                override fun write(source: Buffer, byteCount: Long) {
                    if (byteCount > budget - written) throw BodyBudgetExceeded()
                    written += byteCount
                    super.write(source, byteCount)
                }
            }.buffer()
            return try {
                ChronicleJson.wire.adapter<Any>(type).serializeNulls().toJson(JsonWriter.of(sink), value)
                sink.flush()
                CollectedUploadBody(output.readByteString())
            } catch (_: BodyBudgetExceeded) {
                null
            }
        }
    }
}

private class BodyBudgetExceeded : IOException()

/** Use zlib only for collected uploads where it saves more than 64 bytes. */
internal object DeflateCollectedUploads : Interceptor {
    const val CONTENT_ENCODING = "Content-Encoding"
    const val DEFLATE = "deflate"

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val body = request.body as? CollectedUploadBody<*> ?: return chain.proceed(request)
        if (request.header(CONTENT_ENCODING) != null) return chain.proceed(request)
        val compressed = deflate(body) ?: return chain.proceed(request)
        return chain.proceed(request.newBuilder().header(CONTENT_ENCODING, DEFLATE)
            .method(request.method, compressed.toRequestBody(body.contentType())).build())
    }

    fun deflate(body: CollectedUploadBody<*>): ByteString? {
        if (body.contentLength() < 1024) return null
        val output = Buffer()
        DeflaterSink(output, Deflater()).buffer().use { body.writeTo(it) }
        return if (output.size + 64 < body.contentLength()) output.readByteString() else null
    }
}
