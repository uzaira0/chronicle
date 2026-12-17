package com.openlattice.chronicle.collection.sensors

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import com.openlattice.chronicle.utils.registerPrivateReceiver
import java.util.PriorityQueue
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Deferred-execution seam for the sensor duty cycle (refactor plan §9.1 step 8).
 *
 * The legacy `HardwareSensorService` drove its duty cycle directly off a
 * [ScheduledExecutorService]: `scheduler.schedule({...}, activeSeconds, SECONDS)`. That
 * is impossible to unit-test deterministically — the test would have to sleep for real
 * wall-clock seconds. [SensorRuntimeController] schedules its active/idle phases through
 * this interface so a JVM unit test can supply a [ManualSensorRuntimeScheduler] that runs
 * tasks synchronously and lets the test step the duty cycle by hand.
 *
 * Production wires [WakingSensorRuntimeScheduler]: a single-thread scheduled executor for
 * awake-time delays, and an allow-while-idle alarm for each burst start so the duty cycle
 * survives sleep and Doze.
 *
 */
public interface SensorRuntimeScheduler {

    /** Runs [task] on the scheduler thread after [delaySeconds] of awake time. */
    public fun schedule(delaySeconds: Long, task: () -> Unit)

    /**
     * Runs [task] on the scheduler thread after [delaySeconds] of elapsed time, sleep included, waking the device for it,
     * in Doze too: the start of the next sensor burst. The device stays awake until [task] returns.
     */
    public fun scheduleWakeup(delaySeconds: Long, task: () -> Unit): Unit = schedule(delaySeconds, task)

    /** Keeps the CPU awake until the returned handle closes, for at most [timeoutSeconds]. */
    public fun keepAwake(timeoutSeconds: Long): AutoCloseable = AutoCloseable {}

    /** Runs [task] on the scheduler thread as soon as possible. */
    public fun execute(task: () -> Unit)

    /** Whether the scheduler has been shut down — a scheduled phase checks this before re-arming. */
    public fun isShutdown(): Boolean

    /** Stops the scheduler and abandons any pending phase. */
    public fun shutdown()
}

/**
 * Production [SensorRuntimeScheduler]: a single-thread [ScheduledExecutorService] for the phases that run while the device
 * is awake, and one `AlarmManager.setAndAllowWhileIdle` alarm on the elapsed clock for the next burst start. The executor's
 * delays count only awake time, so once the CPU slept and Doze began the duty cycle used to stop (a tablet left unplugged
 * lost motion data for 21.5 of 34 hours). The alarm wakes the device and the alarm broadcast's own wake lock is kept
 * until the burst has taken its [keepAwake] lock. Wakeups due within [WAKEUP_BATCH_MILLIS] of the earliest run on the
 * same alarm, so the sensors' cycles share one alarm: an app's allow-while-idle alarms are rationed (on the API 36
 * emulator `dumpsys alarm` shows allow_while_idle_quota=72 per allow_while_idle_window=1h; the Doze page still says once
 * per nine minutes).
 *
 * The alarm is inexact: Android may deliver it up to three quarters of the delay late, and on the API 36 emulator it did
 * (window=+1m7s499ms on a 90 s gap, delivered at the window's end), so the executor also starts each wakeup at its due
 * time while the device is awake. Whichever comes first starts the burst; the other finds it gone.
 */
public class WakingSensorRuntimeScheduler(context: Context) : SensorRuntimeScheduler {

    private val appContext = context.applicationContext
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val alarms = appContext.getSystemService(AlarmManager::class.java)
    private val power = appContext.getSystemService(PowerManager::class.java)
    private val action = "${appContext.packageName}.SENSOR_BURST.${UUID.randomUUID()}"
    private val wakeups = PriorityQueue<Wakeup>(compareBy<Wakeup>({ it.dueElapsedMillis }, { it.order }))
    private val wakeLocks = mutableSetOf<PowerManager.WakeLock>()
    private var nextOrder = 0L
    private val alarm = PendingIntent.getBroadcast(appContext, 0, Intent(action).setPackage(appContext.packageName),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // The alarm's wake lock ends when this returns; hold the device until the due bursts have started.
            val bridge = keepAwake(ALARM_BRIDGE_SECONDS)
            try { scheduler.execute { startDueWakeups(bridge) } }
            catch (_: RejectedExecutionException) { bridge.close() }
        }
    }

    private class Wakeup(val dueElapsedMillis: Long, val order: Long, val task: () -> Unit)

    init {
        // The alarm's PendingIntent is sent as this app, so the private receiver's permission admits it.
        registerPrivateReceiver(appContext, receiver, IntentFilter(action))
    }

    override fun schedule(delaySeconds: Long, task: () -> Unit) {
        scheduler.schedule(task, delaySeconds, TimeUnit.SECONDS)
    }

    override fun scheduleWakeup(delaySeconds: Long, task: () -> Unit) {
        synchronized(wakeups) {
            if (scheduler.isShutdown) throw RejectedExecutionException("Sensor scheduler is shut down")
            wakeups.add(Wakeup(SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(delaySeconds), nextOrder++, task))
            armEarliest()
        }
        scheduler.schedule(Runnable { startDueWakeups(keepAwake(ALARM_BRIDGE_SECONDS)) }, delaySeconds, TimeUnit.SECONDS)
    }

    override fun keepAwake(timeoutSeconds: Long): AutoCloseable = synchronized(wakeups) {
        if (scheduler.isShutdown) return@synchronized AutoCloseable {}
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire(TimeUnit.SECONDS.toMillis(timeoutSeconds))
        }
        wakeLocks.add(lock)
        AutoCloseable {
            synchronized(wakeups) {
                if (wakeLocks.remove(lock) && lock.isHeld) lock.release()
            }
        }
    }

    override fun execute(task: () -> Unit) {
        scheduler.execute(task)
    }

    override fun isShutdown(): Boolean = scheduler.isShutdown

    override fun shutdown() {
        scheduler.shutdownNow()
        synchronized(wakeups) {
            // Cancelled phase tasks cannot close their wake-lock handles.
            wakeLocks.forEach { if (it.isHeld) it.release() }
            wakeLocks.clear()
            wakeups.clear()
            alarms.cancel(alarm)
        }
        runCatching { appContext.unregisterReceiver(receiver) }
    }

    /**
     * On the scheduler thread: arms the next alarm and queues every wakeup due now or within the batch window, each as a
     * task of its own like every other phase, so one that fails leaves the others' cycles running. [bridge] is released
     * after them: the executor runs its tasks in order on one thread.
     */
    private fun startDueWakeups(bridge: AutoCloseable) {
        val due = synchronized(wakeups) {
            val horizon = SystemClock.elapsedRealtime() + WAKEUP_BATCH_MILLIS
            buildList { while (wakeups.peek()?.let { it.dueElapsedMillis <= horizon } == true) add(wakeups.poll()!!.task) }
                .also { armEarliest() }
        }
        try {
            due.forEach { task -> scheduler.submit(Runnable { task() }) }
            scheduler.execute { bridge.close() }
        } catch (_: RejectedExecutionException) {
            bridge.close()
        }
    }

    /** Caller holds [wakeups]. One alarm, at the earliest pending wakeup; replacing the PendingIntent moves it. */
    private fun armEarliest() {
        val next = wakeups.peek()
        if (next == null) alarms.cancel(alarm)
        else alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, next.dueElapsedMillis, alarm)
    }

    private companion object {
        const val WAKE_LOCK_TAG = "chronicle:sensorBurst"
        const val WAKEUP_BATCH_MILLIS = 10_000L
        const val ALARM_BRIDGE_SECONDS = 30L
    }
}
