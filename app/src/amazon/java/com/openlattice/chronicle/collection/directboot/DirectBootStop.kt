package com.openlattice.chronicle.collection.directboot

import android.content.Context
import com.openlattice.chronicle.storage.ChronicleDb
import com.openlattice.chronicle.storage.SensorSampleEntry
import com.openlattice.chronicle.storage.UploadServerEntity

/** This distribution has no pre-unlock hardware sample file. */
internal object DirectBootStop {
    fun revokeWriters() = Unit
    fun beginTerminalStop(context: Context) = Unit
    fun retire(context: Context, owner: UploadServerEntity) = Unit
    fun finish(context: Context, db: ChronicleDb, owner: UploadServerEntity) = Unit
    fun settle(context: Context, db: ChronicleDb, owner: UploadServerEntity,
               removed: (SensorSampleEntry) -> Boolean) = Unit
    fun visit(context: Context, db: ChronicleDb, owner: UploadServerEntity, terminal: Boolean,
              batch: (List<SensorSampleEntry>) -> Unit) = Unit
}
