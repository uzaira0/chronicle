package com.openlattice.chronicle.receivers.lifecycle

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.services.lifecycle.DeviceLifecycleEventRecorder
import com.openlattice.chronicle.services.lifecycle.DeviceStateSampler

class PowerSaveModeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) return
        DeviceLifecycleEventRecorder.recordBroadcast(context, AndroidCollectionSource.DEVICE_SETTINGS) {
            DeviceStateSampler(context).powerSaveEvent()
        }
    }
}
