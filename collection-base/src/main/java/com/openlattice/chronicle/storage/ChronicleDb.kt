package com.openlattice.chronicle.storage

import android.content.Context
import android.util.Log
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import java.io.File
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

private const val TAG = "ChronicleDb"
private const val ENCRYPTED_DB_NAME = "chronicle_encrypted"

@Database(
    entities = [
        QueueEntry::class,
        UserQueueEntry::class,
        SensorSampleEntry::class,
        BatterySampleEntry::class,
        InteractionSampleEntry::class,
        AudioActivitySampleEntry::class,
        AudioContentSampleEntry::class,
        NotificationActivitySampleEntry::class,
        SleepSampleEntry::class,
        ActivityRecognitionSampleEntry::class,
        HealthMetricSampleEntry::class,
        ConnectivityStateSampleEntry::class,
        AppNetworkUsageSampleEntry::class,
        DeviceSettingsSampleEntry::class,
        SystemEventSampleEntry::class,
        InAppSectionSampleEntry::class,
        NotificationSampleEntry::class,
        SharedDeviceUseSampleEntry::class,
        UploadServerEntity::class,
        SensorSampleDeadLetterEntity::class,
        UploadStatsEntity::class,
        UsagePollCheckpointEntity::class,
        CollectionModuleStateEntity::class,
        UploadDiagnosticEntity::class,
        LocalDataQuarantineEntity::class,
        LifecycleStateEntity::class,
        UploadQueueEvidence::class,
        PendingCollectionAckEntity::class,
        CaptureOrder::class, BackupPayload::class, BackupCopy::class, BackupStatus::class,
        ReleaseSpan::class, ReleaseCount::class, CapturePolicy::class,
    ],
    version = ChronicleDb.VERSION
)
abstract class ChronicleDb : RoomDatabase() {
    abstract fun queueEntryData(): StorageQueue
    abstract fun userQueueEntryData(): UserStorageQueue
    abstract fun restrictedArtifactErasureDao(): RestrictedArtifactErasureDao
    abstract fun sensorSampleDao(): SensorSampleDao
    abstract fun batterySampleDao(): BatterySampleDao
    abstract fun connectivityStateSampleDao(): ConnectivityStateSampleDao
    abstract fun appNetworkUsageSampleDao(): AppNetworkUsageSampleDao
    abstract fun deviceSettingsSampleDao(): DeviceSettingsSampleDao
    abstract fun systemEventSampleDao(): SystemEventSampleDao
    abstract fun inAppSectionSampleDao(): InAppSectionSampleDao
    abstract fun notificationSampleDao(): NotificationSampleDao
    abstract fun sharedDeviceUseSampleDao(): SharedDeviceUseSampleDao
    abstract fun uploadServerDao(): UploadServerDao
    abstract fun uploadStatsDao(): UploadStatsDao
    abstract fun usagePollCheckpointDao(): UsagePollCheckpointDao
    abstract fun lifecycleStateDao(): LifecycleStateDao
    abstract fun uploadQueueEvidenceDao(): UploadQueueEvidenceDao
    abstract fun collectionModuleStateDao(): CollectionModuleStateDao
    abstract fun uploadDiagnosticDao(): UploadDiagnosticDao
    abstract fun localDataQuarantineDao(): LocalDataQuarantineDao
    abstract fun pendingCollectionAckDao(): PendingCollectionAckDao

    companion object {
        /** The reset release is version 1; a pre-reset database is refused and kept for recovery. */
        const val VERSION = 11
        /** Every upgrade from version 1, in order; the builder and the migration test both read this list. */
        val ALL_MIGRATIONS: List<Migration> = listOf(DECISION_SEQ_MIGRATION, STORED_INSTANT_MIGRATION,
            BATTERY_PROVENANCE_MIGRATION, QUEUED_TIME_MIGRATION, SENSOR_CAPTURE_TIME_MIGRATION, QUEUE_CAPTURE_TIME_MIGRATION,
            SOURCE_ID_MIGRATION, BACKUP_MIGRATION, REPLAY_MIGRATION, SEPARATED_TYPES_MIGRATION)

        @Volatile
        private var INSTANCE: ChronicleDb? = null

        fun getInstance(context: Context): ChronicleDb {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: openEncryptedDatabase(context).also { INSTANCE = it }
            }
        }

        fun openEncryptedDatabase(context: Context, databaseName: String = ENCRYPTED_DB_NAME): ChronicleDb {
            System.loadLibrary("sqlcipher")

            val passphrase = DatabaseKeyManager.getPassphrase(
                context,
                allowCreate = recoverySourceFiles(context, databaseName).isEmpty()
            )
            val factory = SupportOpenHelperFactory(passphrase)

            return runCatching {
                val db = buildRoomInstance(context, factory, databaseName)
                db.openHelper.writableDatabase
                db
            }.getOrElse { failure ->
                // The open helper needs this exact array for later pool reopens. Clear it only on failed opens.
                passphrase.fill(0)
                if (failure !is Exception || failure is LocalStoreRecoveryRequiredException) throw failure
                Log.e(TAG, "Encrypted database open failed; preserving the database bundle for recovery.")
                throw LocalStoreRecoveryRequiredException(
                    LocalStoreRecoveryReason.DATABASE_OPEN_FAILED,
                    failure
                )
            }
        }

        fun buildRoomInstance(context: Context, factory: SupportSQLiteOpenHelper.Factory, databaseName: String = ENCRYPTED_DB_NAME): ChronicleDb {
            return Room.databaseBuilder(
                context.applicationContext,
                ChronicleDb::class.java,
                databaseName
            )
                .openHelperFactory(SchemaRefusalFactory(factory))
                .apply { ALL_MIGRATIONS.forEach { addMigrations(it) } }
                .addCallback(UPLOAD_EVIDENCE_CALLBACK)
                .build()
        }

        internal fun recoverySourceFiles(context: Context, databaseName: String = ENCRYPTED_DB_NAME): List<File> {
            val dbFile = context.getDatabasePath(databaseName)
            return listOf("", "-wal", "-shm", "-journal")
                .map { suffix -> File(dbFile.absolutePath + suffix) }.filter(File::exists)
        }

        /** Called only after [LocalStoreRecoveryManager] has encrypted and verified every source. */
        internal fun resetAfterVerifiedRecoveryBundle(context: Context) = synchronized(this) {
            INSTANCE?.close()
            INSTANCE = null
            recoverySourceFiles(context).forEach { it.delete() }
            check(recoverySourceFiles(context).isEmpty()) {
                "Failed to remove the local database after preserving its recovery bundle"
            }
        }
    }
}

/**
 * Room refuses a store it decrypted when the store holds another build's schema: an identity hash it does not know or
 * a version with no migration path. It reports both as [IllegalStateException] from its open callback, which this
 * factory turns into [LocalStoreRecoveryReason.LOCAL_SCHEMA_REPLACED] so the participant is told the app was updated.
 */
private class SchemaRefusalFactory(private val delegate: SupportSQLiteOpenHelper.Factory) : SupportSQLiteOpenHelper.Factory {
    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
        val room = configuration.callback
        val callback = object : SupportSQLiteOpenHelper.Callback(room.version) {
            override fun onConfigure(db: SupportSQLiteDatabase) {
                room.onConfigure(db)
                if (db.version == 0) db.execSQL("PRAGMA auto_vacuum=INCREMENTAL")
            }
            override fun onCreate(db: SupportSQLiteDatabase) = room.onCreate(db)
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                refused { room.onUpgrade(db, oldVersion, newVersion) }
            override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                refused { room.onDowngrade(db, oldVersion, newVersion) }
            override fun onOpen(db: SupportSQLiteDatabase) = refused { room.onOpen(db) }
            override fun onCorruption(db: SupportSQLiteDatabase) = room.onCorruption(db)
        }
        return delegate.create(
            SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                .name(configuration.name)
                .callback(callback)
                .noBackupDirectory(configuration.useNoBackupDirectory)
                .allowDataLossOnRecovery(configuration.allowDataLossOnRecovery)
                .build(),
        )
    }

    private fun refused(open: () -> Unit) = try {
        open()
    } catch (e: LocalStoreRecoveryRequiredException) {
        throw e
    } catch (e: IllegalStateException) {
        throw LocalStoreRecoveryRequiredException(LocalStoreRecoveryReason.LOCAL_SCHEMA_REPLACED, e)
    }
}
