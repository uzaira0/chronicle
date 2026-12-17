package com.openlattice.chronicle.receivers.lifecycle

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.openlattice.chronicle.time.CaptureZones

/** Available during direct boot. Never opens credential storage or starts collection. */
class CaptureZoneReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_TIMEZONE_CHANGED -> CaptureZones.changed(intent.getStringExtra("time-zone"))
            Intent.ACTION_TIME_CHANGED -> CaptureZones.start()
        }
    }
}
