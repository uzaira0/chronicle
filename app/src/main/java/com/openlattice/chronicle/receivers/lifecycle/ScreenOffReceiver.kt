package com.openlattice.chronicle.receivers.lifecycle

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import com.openlattice.chronicle.utils.recoverLocalFailure
import com.openlattice.chronicle.collection.identification.SharedDeviceUseSpans
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Ends the open Shared Device Use answer when the screen turns off (ACTION_SCREEN_OFF, delivered only to receivers
 * registered at run time). Registered with the identification receivers while Shared Device Use runs.
 */
class ScreenOffReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_SCREEN_OFF) return
        val at = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val appContext = context.applicationContext
        val pending = runCatching { goAsync() }.getOrNull()
        try {
            EXECUTOR.execute {
                try {
                    recoverLocalFailure<Unit>({
                        SharedDeviceUseSpans.of(appContext).screenOff(at, elapsed)
                    }) { error ->
                        Log.w(TAG, "Shared Device Use span not closed: ${error.javaClass.simpleName}")
                    }
                } finally {
                    pending?.finish()
                }
            }
        } catch (error: RejectedExecutionException) {
            pending?.finish()
            Log.w(TAG, "Screen-off executor rejected work", error)
        }
    }

    private companion object {
        const val TAG = "ScreenOffReceiver"
        val EXECUTOR = Executors.newSingleThreadExecutor()
    }
}
