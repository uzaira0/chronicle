package com.openlattice.chronicle.api

import android.os.Build
import com.openlattice.chronicle.api.ChronicleStudyApi.Companion.API_KEY_HEADER
import com.openlattice.chronicle.api.ChronicleStudyApi.Companion.RANDOM_DEVICE_ID_HEADER
import com.openlattice.chronicle.collection.CollectionUploadEvidence
import com.openlattice.chronicle.generated.ChronicleHeaders

/**
 * Named upload metadata; Retrofit omits absent optional credentials and settings evidence. Every upload names the
 * phone model ([ChronicleHeaders.DEVICE_MODEL_HEADER]), so the server records a different phone under the same
 * enrollment.
 */
class CollectedUploadHeaders(private val randomDeviceId: String, private val apiKey: String?, val settingsVersion: Int? = null,
                             val decisionSeq: Long? = null) {
    fun toMap(): Map<String, String> = buildMap {
        put(RANDOM_DEVICE_ID_HEADER, randomDeviceId)
        apiKey?.let { put(API_KEY_HEADER, it) }
        settingsVersion?.let { put(CollectionUploadEvidence.SETTINGS_VERSION_HEADER, it.toString()) }
        decisionSeq?.let { put(CollectionUploadEvidence.DECISION_SEQ_HEADER, it.toString()) }
        put(ChronicleHeaders.DEVICE_MODEL_HEADER, deviceModelHeaderValue())
    }

    override fun toString(): String = "CollectedUploadHeaders(redacted)"
}

/**
 * Build.MODEL as a header value: OkHttp refuses a header with characters outside printable ASCII, so those are
 * replaced, and the value is cut to the 255 characters AndroidDevice.model allows. A blank model is "unknown".
 */
fun deviceModelHeaderValue(model: String? = Build.MODEL): String =
    model.orEmpty().map { if (it in ' '..'~') it else '?' }.joinToString("").trim().take(255).ifEmpty { "unknown" }
