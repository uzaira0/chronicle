package com.openlattice.chronicle.services.sensors

import com.openlattice.chronicle.android.AndroidSensorSample
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.storage.SensorSampleEntry
import java.time.OffsetDateTime
import java.util.UUID

internal const val MAX_SENSOR_VALUE_COUNT = 16
internal const val MAX_SENSOR_VALUES_JSON_CHARS = 512

/**
 * Converts persisted sensor rows to the public Chronicle API model.
 *
 * Kept small and package-visible so tests can validate the exact upload contract without
 * needing to run a Worker or talk to a server. Malformed rows throw, matching the upload
 * delegate's corrupt-sample skip path.
 */
internal fun SensorSampleEntry.toAndroidSensorSample(protobuf: Boolean = false): AndroidSensorSample {
    val values = parseSensorValues(valuesJson, protobuf)
    if (protobuf) {
        require(values.isNotEmpty() || x != null)
        require(accuracy == null || accuracy in -128..127)
    }
    return AndroidSensorSample(
        id = UUID.fromString(id),
        sensor = AndroidSensorType.valueOf(sensorType),
        timestamp = OffsetDateTime.parse(timestamp),
        timezone = timezone,
        x = exactAxis(x, values, 0),
        y = exactAxis(y, values, 1),
        z = exactAxis(z, values, 2),
        w = exactAxis(w, values, 3),
        accuracy = accuracy,
        values = values,
    )
}

/**
 * An axis column holds the reading's value at [index], but SQLite keeps a REAL `-0.0` as integer 0 and returns `+0.0`.
 * The values text keeps the reading exactly, so the axis is taken from it when it is the same number.
 */
private fun exactAxis(column: Float?, values: List<Float>, index: Int): Float? {
    val stored = column ?: return null
    val exact = values.getOrNull(index) ?: return stored
    return if (exact.toDouble() == stored.toDouble()) exact else stored
}

internal fun parseSensorValues(valuesJson: String?, protobuf: Boolean = false): List<Float> {
    if (valuesJson.isNullOrBlank()) return emptyList()

    val trimmed = valuesJson.trim()
    require(trimmed.length <= MAX_SENSOR_VALUES_JSON_CHARS) {
        "sensor values exceed the local size limit"
    }
    require(trimmed.startsWith("[") && trimmed.endsWith("]")) {
        "sensor values must be a JSON-style numeric array"
    }

    val body = trimmed.removePrefix("[").removeSuffix("]").trim()
    if (body.isEmpty()) return emptyList()

    val tokens = body.split(",")
    require(tokens.size <= MAX_SENSOR_VALUE_COUNT) {
        "sensor values exceed the $MAX_SENSOR_VALUE_COUNT-value contract"
    }
    return tokens.map { token ->
        if (protobuf && token.trim().startsWith("bits:")) {
            return@map Float.fromBits(token.trim().removePrefix("bits:").toUInt(16).toInt())
        }
        val value = token.trim().toFloatOrNull()
            ?: throw IllegalArgumentException("sensor value is not numeric")
        require(value.isFinite()) { "sensor value must be finite" }
        value
    }
}
