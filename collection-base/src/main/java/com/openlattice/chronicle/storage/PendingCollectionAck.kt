package com.openlattice.chronicle.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * A collection acknowledgment waiting for delivery. It lives in the same store as the module decisions so a
 * decision and its acknowledgment commit in one transaction, and a local-store reset clears both.
 */
@Entity(tableName = "pending_collection_acks", indices = [Index(value = ["stableKey"], unique = true)])
data class PendingCollectionAckEntity(
    @PrimaryKey(autoGenerate = true) val sequence: Long = 0,
    val stableKey: String,
    val record: String,
)

@Dao
interface PendingCollectionAckDao {
    @Query("SELECT * FROM pending_collection_acks ORDER BY sequence")
    fun getAll(): List<PendingCollectionAckEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertAll(rows: List<PendingCollectionAckEntity>)

    @Query("DELETE FROM pending_collection_acks")
    fun clear()
}

/**
 * The fields that identify an acknowledgment record, and its [PendingCollectionAckEntity.stableKey]: the app's record
 * and the database migration that rewrote stored source ids both key rows with [stableKey].
 */
data class PendingCollectionAckKey(
    val serverId: Long,
    val studyId: String?,
    val participantId: String?,
    val sourceRandomDeviceId: String?,
    val acceptedSourceIds: List<String>,
    val declinedSourceIds: List<String>,
    val unavailableSourceIds: List<String>,
    val trigger: String,
    val acknowledgedAt: String,
    val settingsVersion: Int?,
    val disclosureVersion: String?,
    val manifestDigest: String?,
    val decisionSeq: Long?,
) {
    val stableKey: String
        get() = listOf(
            serverId.toString(),
            studyId.orEmpty(),
            participantId.orEmpty(),
            sourceRandomDeviceId.orEmpty(),
            acceptedSourceIds.sorted().joinToString(","),
            declinedSourceIds.sorted().joinToString(","),
            unavailableSourceIds.sorted().joinToString(","),
            trigger,
            acknowledgedAt,
            settingsVersion?.toString().orEmpty(),
            disclosureVersion.orEmpty(),
            manifestDigest.orEmpty(),
            decisionSeq?.toString().orEmpty(),
        ).joinToString("|")
}
