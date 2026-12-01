package com.openlattice.chronicle.storage

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

data class CaptureClockEvidence(val serverTimes: LongRange, val clockEpoch: String)

@Entity(
    tableName = "sensor_samples",
    indices = [Index(value = ["timestamp", "id"], name = "index_sensor_samples_timestamp_id")],
)
data class SensorSampleEntry(
    @PrimaryKey val id: String,
    val sensorType: String,
    val timestamp: String,
    val timezone: String,
    val x: Float?,
    val y: Float?,
    val z: Float?,
    val w: Float?,
    val accuracy: Int?,
    val valuesJson: String? = null,
    val serverCaptureStartMillis: Long? = null,
    val serverCaptureEndMillis: Long? = null,
    val captureClockEpoch: String? = null,
)

/** Sensor rows captured before elapsed evidence was introduced keep their original timestamp and no proof. */
internal val SENSOR_CAPTURE_TIME_MIGRATION = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE sensor_samples ADD COLUMN serverCaptureStartMillis INTEGER")
        db.execSQL("ALTER TABLE sensor_samples ADD COLUMN serverCaptureEndMillis INTEGER")
        db.execSQL("ALTER TABLE sensor_samples ADD COLUMN captureClockEpoch TEXT")
    }
}
