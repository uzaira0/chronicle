package com.openlattice.chronicle.collection.sensors

import android.app.AlarmManager
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.openlattice.chronicle.collection.sink.FakeSensorSampleDao
import com.openlattice.chronicle.collection.sink.SensorSampleSink
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowPowerManager

/**
 * A tablet lying unplugged lost motion data for 21.5 of 34 hours: the duty cycle's delays ran on an executor, with no
 * alarm and no wake lock, so nothing woke the CPU for the next burst. Each burst start is now a wakeup alarm that
 * Doze honours, and the CPU is held awake only for the burst's active seconds.
 */
@RunWith(RobolectricTestRunner::class)
class SensorBurstWakeupTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val alarms get() = shadowOf(context.getSystemService(AlarmManager::class.java))
    private var waking: WakingSensorRuntimeScheduler? = null

    @After fun shutDown() { waking?.shutdown() }

    private fun controller(scheduler: SensorRuntimeScheduler, gateway: FakeSensorGateway = FakeSensorGateway(),
                           settings: FakeSensorRuntimeSettings = FakeSensorRuntimeSettings()) =
        SensorRuntimeController(gateway, settings, SensorSampleSink(FakeSensorSampleDao()), scheduler)

    @Test fun eachBurstStartIsAWakeupAndTheCpuIsHeldOnlyForTheActivePhase() {
        val scheduler = ManualSensorRuntimeScheduler()
        val runtime = controller(scheduler)

        runtime.start()
        assertTrue(runtime.isCollecting)
        assertEquals("the burst holds the CPU", 1, scheduler.heldAwake)
        assertEquals(listOf(30L + SensorRuntimeController.BURST_WAKE_MARGIN_SECONDS), scheduler.awakeTimeouts)

        assertEquals(30L, scheduler.runNext())
        assertFalse(runtime.isCollecting)
        assertEquals("the idle window sleeps", 0, scheduler.heldAwake)
        assertEquals("the next burst starts on a wakeup alarm", listOf(270L), scheduler.wakeupDelays)

        assertEquals(270L, scheduler.runNext())
        assertTrue(runtime.isCollecting)
        assertEquals(1, scheduler.heldAwake)
    }

    @Test fun aSkippedBurstRetriesOnAWakeupWithoutHoldingTheCpu() {
        // Battery at or below 15 %: the active phase is skipped and retried after a full period.
        val scheduler = ManualSensorRuntimeScheduler()
        val runtime = controller(scheduler, FakeSensorGateway().apply { batteryPercent = 15 })

        runtime.start()

        assertFalse(runtime.isCollecting)
        assertEquals(listOf(300L), scheduler.wakeupDelays)
        assertEquals(0, scheduler.heldAwake)
    }

    @Test fun aFullDutySensorStaysAwakeAcrossItsZeroIdleGap() {
        val scheduler = ManualSensorRuntimeScheduler()
        val runtime = controller(scheduler, settings = FakeSensorRuntimeSettings(dutyActive = 60, dutyPeriod = 60))

        runtime.start()
        assertEquals(60L, scheduler.runNext())
        assertEquals("a gap Android's alarms cannot honour is bridged awake", 1, scheduler.heldAwake)
        assertEquals(emptyList<Long>(), scheduler.wakeupDelays)
        assertEquals(0L, scheduler.runNext())
        assertTrue(runtime.isCollecting)
        assertEquals(1, scheduler.heldAwake)
    }

    @Test fun theProductionSchedulerArmsAnAllowWhileIdleElapsedWakeupAndHoldsTheCpuWhileTheBurstStarts() {
        val scheduler = WakingSensorRuntimeScheduler(context).also { waking = it }
        val ran = CountDownLatch(1)
        var heldDuringTask = false
        scheduler.scheduleWakeup(270) {
            heldDuringTask = ShadowPowerManager.getLatestWakeLock()?.isHeld == true
            ran.countDown()
        }

        val alarm = alarms.peekNextScheduledAlarm()!!
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, alarm.getType())
        assertTrue("Doze honours it", alarm.isAllowWhileIdle)
        assertEquals(SystemClock.elapsedRealtime() + 270_000, alarm.triggerAtMs)

        // Android delivers the alarm at its trigger time, never before it.
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(270))
        alarms.fireAlarm(alarm)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue("the burst started", ran.await(5, TimeUnit.SECONDS))
        assertTrue("the alarm's wake lock bridges to the burst", heldDuringTask)
    }

    /**
     * The alarm is inexact. On the API 36 emulator a burst due 90 s on came 157 s on (window=+1m7s499ms, delivered at
     * its end), so a 30 s on / 90 s off accelerometer ran 30 s on / 157 s off while the device was awake.
     */
    @Test fun aBurstDueWhileTheDeviceIsAwakeStartsOnTimeWithoutWaitingForTheAlarm() {
        val scheduler = WakingSensorRuntimeScheduler(context).also { waking = it }
        val ran = CountDownLatch(1)
        scheduler.scheduleWakeup(1) { ran.countDown() }

        assertTrue("no alarm was delivered, and the burst started at its due time", ran.await(5, TimeUnit.SECONDS))
        assertEquals("nothing is left for the alarm", 0, alarms.scheduledAlarms.size)
    }

    @Test fun aBurstTheAlarmStartedIsNotStartedAgainByTheExecutor() {
        val scheduler = WakingSensorRuntimeScheduler(context).also { waking = it }
        val runs = java.util.concurrent.atomic.AtomicInteger()
        scheduler.scheduleWakeup(1) { runs.incrementAndGet() }

        alarms.fireAlarm(alarms.peekNextScheduledAlarm()!!)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        Thread.sleep(2_500)
        val drained = CountDownLatch(1)
        scheduler.execute { drained.countDown() }
        assertTrue(drained.await(5, TimeUnit.SECONDS))
        assertEquals(1, runs.get())
    }

    @Test fun burstsDueTogetherShareOneAlarm() {
        val scheduler = WakingSensorRuntimeScheduler(context).also { waking = it }
        scheduler.scheduleWakeup(270) {}
        scheduler.scheduleWakeup(272) {}
        assertEquals(1, alarms.scheduledAlarms.size)
        val lock = scheduler.keepAwake(45)
        val held = ShadowPowerManager.getLatestWakeLock()!!
        assertTrue(held.isHeld)
        assertEquals("chronicle:sensorBurst", shadowOf(held).tag)
        assertFalse("each burst's lock times out on its own", shadowOf(held).isReferenceCounted)
        lock.close()
        assertFalse(held.isHeld)
        scheduler.shutdown()
        assertEquals("shutdown cancels the alarm", 0, alarms.scheduledAlarms.size)
    }

    @Test fun stoppingMidBurstReleasesEveryHoldEvenThoughTheirTasksAreCancelled() {
        val scheduler = WakingSensorRuntimeScheduler(context).also { waking = it }
        val runtime = controller(scheduler)
        runtime.start()
        val ready = CountDownLatch(1)
        scheduler.execute { ready.countDown() }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        assertTrue(runtime.isCollecting)
        val burst = ShadowPowerManager.getLatestWakeLock()!!
        val pendingClose = scheduler.keepAwake(60)
        val bridge = ShadowPowerManager.getLatestWakeLock()!!
        assertTrue(burst.isHeld)
        assertTrue(bridge.isHeld)

        runtime.stop(isServiceDestroy = true)
        assertFalse(burst.isHeld)
        assertFalse(bridge.isHeld)
        pendingClose.close()
    }
}
