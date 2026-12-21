package com.openlattice.chronicle.receivers.lifecycle

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.services.lifecycle.ACTION_CONNECTIVITY_CHANGE
import com.openlattice.chronicle.services.lifecycle.DeviceLifecycleEventRecorder
import com.openlattice.chronicle.services.lifecycle.DeviceStateSampler
import com.openlattice.chronicle.services.lifecycle.SystemEventRecorder
import com.openlattice.chronicle.services.lifecycle.deviceLifecycleIntentFilter
import com.openlattice.chronicle.services.lifecycle.systemEventActions
import com.openlattice.chronicle.utils.registerSystemBroadcastReceiver

/**
 * Broadcast-time device-state rows while a service registers it ([deviceLifecycleIntentFilter]): the device monitor
 * whenever Battery, Connection Status, Settings History or System Events is on, and HardwareSensorService while it
 * runs for a sensor. Each row goes to its own type's queue:
 * - power connected/disconnected and battery low/okay: Battery rows with the battery reading at the change;
 * - a network change: a Connection Status AVAILABLE or LOST row when the connection changed;
 * - airplane mode: a Connection Status AIRPLANE_MODE_CHANGED row with the new state;
 * - Battery Saver: a Settings History row (its own receiver);
 * - user and work-profile switches, the clock set by hand and Doze: System Events rows ([SystemEventRecorder]).
 */
class DeviceLifecycleReceiver : BroadcastReceiver() {
    private val powerSave = PowerSaveModeReceiver()

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> powerSave.onReceive(context, intent)
            ACTION_CONNECTIVITY_CHANGE -> DeviceStateSampler(context).recordAtReceipt()
            Intent.ACTION_AIRPLANE_MODE_CHANGED ->
                DeviceLifecycleEventRecorder.recordBroadcast(context, AndroidCollectionSource.CONNECTIVITY) {
                    DeviceLifecycleEventRecorder.airplaneModeEvent(intent.getBooleanExtra(EXTRA_AIRPLANE_STATE, false))
                }
            in systemEventActions() -> SystemEventRecorder.recordBroadcast(context, intent)
            else -> DeviceLifecycleEventRecorder.recordBroadcast(context, AndroidCollectionSource.BATTERY) {
                DeviceLifecycleEventRecorder.eventForBroadcast(intent)
            }
        }
    }

    private companion object {
        /** ACTION_AIRPLANE_MODE_CHANGED's boolean extra: true when airplane mode is now on (Intent.java). */
        const val EXTRA_AIRPLANE_STATE = "state"
    }
}

/**
 * One process-wide [DeviceLifecycleReceiver] for every service that wants broadcast-time device state. Two
 * registrations would record each change twice, so the device monitor and
 * HardwareSensorService each [acquire] it and [release] it; the receiver is registered while either holds it.
 */
object DeviceLifecycleRegistration {
    private var holders = 0
    private var receiver: DeviceLifecycleReceiver? = null
    // The application the receiver is registered with; a new one (a fresh test application) starts a fresh count.
    private var registeredOn: Context? = null

    @Synchronized
    fun acquire(context: Context) {
        val app = context.applicationContext
        if (registeredOn !== app) holders = 0
        if (holders++ > 0) return
        registeredOn = app
        SystemEventRecorder.rememberClock(app)
        receiver = DeviceLifecycleReceiver().also {
            registerSystemBroadcastReceiver(app, it, deviceLifecycleIntentFilter())
        }
    }

    @Synchronized
    fun release(context: Context) {
        if (registeredOn !== context.applicationContext || holders == 0 || --holders > 0) return
        receiver?.let { runCatching { context.applicationContext.unregisterReceiver(it) } }
        receiver = null
        registeredOn = null
    }
}
