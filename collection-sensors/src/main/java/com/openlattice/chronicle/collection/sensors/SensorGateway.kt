package com.openlattice.chronicle.collection.sensors

import android.content.Context
import android.content.pm.PackageManager
import com.openlattice.chronicle.collection.state.CollectionPersistenceGuard
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.openlattice.chronicle.android.AndroidSensorType
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.openlattice.chronicle.collection.permissions.ModulePermissions
import com.openlattice.chronicle.generated.CollectionDefaultValues
import com.openlattice.chronicle.sensors.SensorTypeMapping
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * The single seam over the Android sensor/battery/power-save runtime (refactor plan §9.1
 * guardrail 2 — "direct `SensorManager` access must live in the sensor runtime/service
 * package only").
 *
 * [SensorRuntimeController] holds the duty-cycle, buffer, power-save and critical-battery
 * logic but never touches `SensorManager`, `BatteryManager` or `PowerManager` directly —
 * it drives them through this interface. Production wires [AndroidSensorGateway]; JVM
 * unit tests supply a fake gateway so the controller's behaviour (duty cycle, degraded
 * mode, critical-battery stop, buffer flush) is provable without a device.
 *
 * The gateway exposes only the operations the controller needs and reports outcomes as
 * plain values — it has no knowledge of [SensorSampleEntry], the buffer, the duty cycle,
 * or the sink. That keeps the runtime logic in the controller and the Android coupling
 * here.
 *
 */
public interface SensorGateway {

    /** Callback surface for samples emitted while a continuous sensor is registered. */
    public interface SampleListener {
        /**
         * A continuous-sensor sample. [values] is the raw `SensorEvent.values` snapshot;
         * [accuracy] is the `SensorEvent.accuracy`.
         */
        public fun onSample(
            sensorType: AndroidSensorType,
            values: FloatArray,
            accuracy: Int,
            timestamp: OffsetDateTime,
        )

        /** A one-shot trigger-sensor sample. Trigger sensors carry no accuracy. */
        public fun onTrigger(
            sensorType: AndroidSensorType,
            values: FloatArray,
            timestamp: OffsetDateTime,
        )

        public fun onCapturedSample(sensorType: AndroidSensorType, values: FloatArray, accuracy: Int?,
                                    timestamp: OffsetDateTime, origin: CollectionPersistenceGuard) {
            if (accuracy == null) onTrigger(sensorType, values, timestamp)
            else onSample(sensorType, values, accuracy, timestamp)
        }

        public fun onCapturedSample(sensorType: AndroidSensorType, values: FloatArray, accuracy: Int?,
                                    timestamp: OffsetDateTime, origin: CollectionPersistenceGuard, elapsedNanos: Long) {
            onCapturedSample(sensorType, values, accuracy, timestamp, origin)
        }

        /**
         * Reports that a persistent one-shot registration could not be restored after its
         * callback. The controller uses this to relinquish stale ownership and retry.
         */
        public fun onPersistentRegistrationLost(sensorType: AndroidSensorType) {}
    }

    /** Whether the device is currently in power-save mode (drives the degraded mode). */
    public fun isPowerSaveMode(): Boolean

    /**
     * Current battery level percent `0..100`, or a negative value if it cannot be read.
     * Used for the critical-battery stop check before each duty-cycle active phase.
     */
    public fun batteryLevelPercent(): Int

    /**
     * Registers [sensorType] for continuous collection at [samplingPeriodUs] with
     * [maxReportLatencyUs] as the requested upper bound for batch latency. The gateway may
     * reduce or disable batching when guaranteed FIFO capacity or flush-completion ownership
     * is insufficient. Returns `true` if the sensor exists on this device and the listener
     * was registered, `false` if the sensor is unavailable.
     */
    public fun registerContinuousSensor(
        sensorType: AndroidSensorType,
        samplingPeriodUs: Int,
        maxReportLatencyUs: Int,
    ): Boolean

    /**
     * Registers [sensorType] as a **persistent** (always-armed) sensor that stays
     * registered across duty-cycle idle windows — for on-change, one-shot and
     * special-trigger sensors, which emit only on a discrete physical event and would lose
     * almost every event if duty-cycled. The gateway routes one-shot trigger sensors
     * (`SensorTypeMapping.isTriggerSensor`) through `requestTriggerSensor` and the rest
     * through a persistent `registerListener`. Returns `true` if the sensor exists on this
     * device and was armed, `false` if it is unavailable. An on-change sensor's readings are stored by
     * [OnChangeStoragePolicy] at the study's [studyRateHz] for it.
     */
    public fun registerPersistentSensor(
        sensorType: AndroidSensorType,
        studyRateHz: Int = CollectionDefaultValues.SENSOR_RATE_HZ,
    ): Boolean

    /**
     * The Android runtime permissions [sensorType] needs on this device that this app does not hold (the step counter
     * needs activity recognition from Android 10). A sensor with any is not registered: Android would refuse it until
     * access is granted. A sensor the device lacks needs none: no grant could arm it, and the availability report
     * already tells the study it is missing.
     */
    public fun missingPermissions(sensorType: AndroidSensorType): Set<String> = emptySet()

    /**
     * [sensorType] was accepted but stays unarmed until the participant grants [permissions] ([missingPermissions]). Called
     * on the scheduler thread outside the sample lease: the app records missing collection access, which reaches the study
     * and the dashboard.
     */
    public fun reportAccessMissing(sensorType: AndroidSensorType, permissions: Set<String>) {}

    /**
     * Unregisters only the **continuous** (duty-cycled) listeners, leaving persistent
     * sensors armed. Called at the end of each duty-cycle active phase so streaming sensors
     * stop while event sensors keep listening.
     */
    public fun unregisterContinuous()

    /**
     * Unregisters a single **continuous** sensor's listener, leaving every other continuous
     * and persistent sensor untouched. Each sensor runs its own duty cycle,
     * so the active phase of one sensor must be
     * able to end without disturbing the others. A no-op if [sensorType] is not registered.
     */
    public fun unregisterContinuousSensor(sensorType: AndroidSensorType)

    /**
     * Unregisters everything — continuous listeners, persistent listeners and trigger
     * sensors. Called on full stop (service destroy / critical battery shutdown).
     */
    public fun unregisterPersistentSensor(sensorType: AndroidSensorType) {}

    public fun unregisterAll()
}

/**
 * Production [SensorGateway] backed by the Android [SensorManager] / [BatteryManager] /
 * [PowerManager]. This class is the only place in the sensor runtime package that
 * dereferences `SensorManager`.
 *
 * It is constructed per [SensorRuntimeController] (which is constructed per
 * [com.openlattice.chronicle.services.sensors.HardwareSensorService]); it holds the
 * application [Context]-derived system services for the lifetime of the service only,
 * never as a process-wide singleton.
 */
public class AndroidSensorGateway(
    context: Context,
    private val listener: SensorGateway.SampleListener,
    private val captureAdmission: (AndroidSensorType) -> CollectionPersistenceGuard = { CollectionPersistenceGuard.ALLOW },
    private val onAccessMissing: (AndroidSensorType, Set<String>) -> Unit = { _, _ -> },
) : SensorGateway {

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Builds a [SensorEventListener] that forwards each event to the sink as a sample. The first
     * event, when older than [notBeforeNanos], is stamped at [notBeforeNanos]: on registration an
     * on-change sensor replays its last value with the time it last changed (a step counter's last
     * step, possibly before enrollment). That value still holds at registration, so it is observed
     * then. Later events keep their own time.
     */
    private fun sampleListener(
        throttleContinuous: Boolean,
        origin: CollectionPersistenceGuard,
        notBeforeNanos: Long = Long.MIN_VALUE,
        onChange: OnChangeSampleFilter? = null,
    ) = object : SensorEventListener, HeldReadings {
        private var replayFloor = notBeforeNanos
        private var sensorType: AndroidSensorType? = null
        // Stores a held change when its slot opens; runs on the main thread, where Android delivers these events.
        private val storeHeld = Runnable {
            val type = sensorType ?: return@Runnable
            onChange?.flushDue(SystemClock.elapsedRealtimeNanos())?.let { capture(type, it) }
            scheduleHeld()
        }

        override fun onSensorChanged(event: SensorEvent) {
            val sensorType = SensorTypeMapping.fromAndroidType(event.sensor.type) ?: return
            this.sensorType = sensorType
            if (throttleContinuous) {
                continuousRawCallbacks.merge(sensorType, 1L, Long::plus)
                if (shouldDropContinuous(sensorType, event.timestamp)) return
                continuousRetainedSamples.merge(sensorType, 1L, Long::plus)
            }
            if (!origin.isCurrent()) return
            val timestamp = maxOf(event.timestamp, replayFloor)
            replayFloor = Long.MIN_VALUE
            val reading = OnChangeSampleFilter.Reading(event.values.copyOf(), event.accuracy, timestamp)
            if (onChange == null) return capture(sensorType, reading)
            onChange.offer(reading).forEach { capture(sensorType, it) }
            scheduleHeld()
        }

        private fun capture(sensorType: AndroidSensorType, reading: OnChangeSampleFilter.Reading) {
            if (!origin.isCurrent()) return
            listener.onCapturedSample(sensorType, reading.values, reading.accuracy,
                wallClockTimestamp(reading.elapsedNanos), origin, reading.elapsedNanos)
        }

        private fun scheduleHeld() {
            mainHandler.removeCallbacks(storeHeld)
            val slot = onChange?.heldUntilNanos() ?: return
            mainHandler.postDelayed(storeHeld,
                TimeUnit.NANOSECONDS.toMillis(slot - SystemClock.elapsedRealtimeNanos()).coerceAtLeast(0L) + 1)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

        override fun cancelHeld() = mainHandler.removeCallbacks(storeHeld)
    }

    /** A listener that may hold an on-change reading for a later slot; unregistering drops the timer. */
    private interface HeldReadings { fun cancelHeld() }

    // Two distinct listeners so the duty cycle can tear down the continuous (streaming)
    // sensors at the end of each active phase while the persistent (on-change) sensors stay
    // armed — `unregisterListener(listener)` removes a listener from *all* its sensors, so a
    // shared listener could not be torn down selectively.
    private val continuousListeners = ConcurrentHashMap<AndroidSensorType, SensorEventListener>()
    private val persistentListeners = ConcurrentHashMap<AndroidSensorType, SensorEventListener>()

    private val triggerLock = Any()
    private val triggerListeners = mutableMapOf<Sensor, TriggerEventListener>()
    private val continuousSamplingPeriodsNanos = ConcurrentHashMap<AndroidSensorType, Long>()
    private val continuousNextDeadlineNanos = ConcurrentHashMap<AndroidSensorType, Long>()
    private val continuousStartedNanos = ConcurrentHashMap<AndroidSensorType, Long>()
    private val continuousRawCallbacks = ConcurrentHashMap<AndroidSensorType, Long>()
    private val continuousRetainedSamples = ConcurrentHashMap<AndroidSensorType, Long>()

    override fun isPowerSaveMode(): Boolean {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isPowerSaveMode
    }

    override fun batteryLevelPercent(): Int {
        val bm = appContext.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }

    override fun registerContinuousSensor(
        sensorType: AndroidSensorType,
        samplingPeriodUs: Int,
        maxReportLatencyUs: Int,
    ): Boolean = registerIfPermitted(sensorType) {
        val androidType = SensorTypeMapping.toAndroidType(sensorType)
        val sensor = sensorManager.getDefaultSensor(androidType) ?: return@registerIfPermitted false
        val effectiveReportLatencyUs = dutyCycledReportLatencyUs(
            requestedLatencyUs = maxReportLatencyUs,
            samplingPeriodUs = samplingPeriodUs,
            fifoReservedEventCount = sensor.fifoReservedEventCount,
            canAwaitFlushCompletion = false,
        )
        continuousSamplingPeriodsNanos[sensorType] = samplingPeriodUs.toLong().coerceAtLeast(0L) * 1_000L
        continuousNextDeadlineNanos.remove(sensorType)
        continuousStartedNanos[sensorType] = SystemClock.elapsedRealtimeNanos()
        continuousRawCallbacks[sensorType] = 0L
        continuousRetainedSamples[sensorType] = 0L
        val origin = captureAdmission(sensorType)
        if (!origin.isCurrent()) return@registerIfPermitted false
        val registeredListener = sampleListener(throttleContinuous = true, origin)
        if (!sensorManager.registerListener(
                registeredListener,
                sensor,
                samplingPeriodUs,
                effectiveReportLatencyUs,
            )
        ) {
            clearContinuousMetrics(sensorType)
            return@registerIfPermitted false
        }
        continuousListeners.put(sensorType, registeredListener)?.let(sensorManager::unregisterListener)
        true
    }

    override fun registerPersistentSensor(sensorType: AndroidSensorType, studyRateHz: Int): Boolean =
        registerIfPermitted(sensorType) {
            if (SensorTypeMapping.isTriggerSensor(sensorType)) {
                registerTriggerSensor(sensorType)
            } else {
                registerOnChangeSensor(sensorType, studyRateHz)
            }
        }

    override fun missingPermissions(sensorType: AndroidSensorType): Set<String> {
        if (sensorManager.getDefaultSensor(SensorTypeMapping.toAndroidType(sensorType)) == null) return emptySet()
        return ModulePermissions.runtimePermissionsFor(listOf(AndroidCollectionSource.forSensor(sensorType)), Build.VERSION.SDK_INT)
            .filterTo(linkedSetOf()) { appContext.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    override fun reportAccessMissing(sensorType: AndroidSensorType, permissions: Set<String>): Unit =
        onAccessMissing(sensorType, permissions)

    private fun registerIfPermitted(sensorType: AndroidSensorType, register: () -> Boolean): Boolean {
        if (missingPermissions(sensorType).isNotEmpty()) return false
        return try {
            register()
        } catch (error: SecurityException) {
            Log.w(TAG, "Sensor registration denied for ${sensorType.name}", error)
            false
        }
    }

    /**
     * On-change / special-trigger sensors (e.g. tiltDetector, light, proximity, screen
     * orientation, the Samsung vendor sensors): registered with the persistent listener and
     * left armed across duty-cycle idle windows. The reporting rate is hardware-driven (on
     * change), so [SensorManager.SENSOR_DELAY_NORMAL] is advisory and devices deliver repeats far
     * faster than the value changes; [OnChangeStoragePolicy] decides which readings are stored.
     */
    private fun registerOnChangeSensor(sensorType: AndroidSensorType, studyRateHz: Int): Boolean {
        val androidType = SensorTypeMapping.toAndroidType(sensorType)
        val sensor = sensorManager.getDefaultSensor(androidType) ?: return false
        val origin = captureAdmission(sensorType)
        if (!origin.isCurrent()) return false
        val onChange = OnChangeStoragePolicy.maxRateHz(sensorType, studyRateHz)?.let {
            OnChangeSampleFilter(TimeUnit.SECONDS.toNanos(1) / it)
        }
        val registeredListener = sampleListener(throttleContinuous = false, origin, SystemClock.elapsedRealtimeNanos(), onChange)
        if (!sensorManager.registerListener(registeredListener, sensor, SensorManager.SENSOR_DELAY_NORMAL)) {
            return false
        }
        persistentListeners.put(sensorType, registeredListener)?.let(::unregisterPersistentListener)
        return true
    }

    private fun unregisterPersistentListener(listener: SensorEventListener) {
        sensorManager.unregisterListener(listener)
        (listener as? HeldReadings)?.cancelHeld()
    }

    /** One-shot trigger sensors (significantMotion): armed via requestTriggerSensor, self-re-arming. */
    private fun registerTriggerSensor(sensorType: AndroidSensorType): Boolean {
        val androidType = SensorTypeMapping.toAndroidType(sensorType)
        val sensor = sensorManager.getDefaultSensor(androidType) ?: return false
        val origin = captureAdmission(sensorType)
        if (!origin.isCurrent()) return false
        lateinit var triggerListener: TriggerEventListener
        triggerListener = object : TriggerEventListener() {
            override fun onTrigger(event: TriggerEvent) {
                // Android consumed this one-shot registration before invoking us. Relinquish
                // ownership even when admission changed; retry/rearm happens on the scheduler.
                val owned = synchronized(triggerLock) {
                    (triggerListeners[sensor] === this).also { if (it) triggerListeners.remove(sensor) }
                }
                if (!owned) return
                try {
                    if (origin.isCurrent()) listener.onCapturedSample(sensorType, event.values.copyOf(), null,
                        wallClockTimestamp(event.timestamp), origin, event.timestamp)
                } finally {
                    listener.onPersistentRegistrationLost(sensorType)
                }
            }
        }
        return synchronized(triggerLock) {
            if (sensorManager.requestTriggerSensor(triggerListener, sensor)) {
                triggerListeners[sensor] = triggerListener
                true
            } else {
                false
            }
        }
    }

    override fun unregisterContinuous() {
        continuousSamplingPeriodsNanos.keys.toList().forEach(::logRealizedRate)
        continuousListeners.values.forEach(sensorManager::unregisterListener)
        continuousListeners.clear()
        continuousSamplingPeriodsNanos.clear()
        continuousNextDeadlineNanos.clear()
        continuousStartedNanos.clear()
        continuousRawCallbacks.clear()
        continuousRetainedSamples.clear()
    }

    override fun unregisterContinuousSensor(sensorType: AndroidSensorType) {
        val androidType = SensorTypeMapping.toAndroidType(sensorType)
        val sensor = sensorManager.getDefaultSensor(androidType)
        // The two-arg overload removes continuousListener from this sensor only, leaving its
        // registration for every other continuous sensor intact.
        continuousListeners.remove(sensorType)?.let { sensorManager.unregisterListener(it, sensor) }
        logRealizedRate(sensorType)
        clearContinuousMetrics(sensorType)
    }

    override fun unregisterPersistentSensor(sensorType: AndroidSensorType) {
        persistentListeners.remove(sensorType)?.let(::unregisterPersistentListener)
        val sensor = sensorManager.getDefaultSensor(SensorTypeMapping.toAndroidType(sensorType)) ?: return
        val trigger = synchronized(triggerLock) { triggerListeners.remove(sensor) }
        if (trigger != null) sensorManager.cancelTriggerSensor(trigger, sensor)
    }

    override fun unregisterAll() {
        continuousSamplingPeriodsNanos.keys.toList().forEach(::logRealizedRate)
        continuousListeners.values.forEach(sensorManager::unregisterListener)
        continuousListeners.clear()
        persistentListeners.values.forEach(::unregisterPersistentListener)
        persistentListeners.clear()
        val triggersToCancel = synchronized(triggerLock) {
            triggerListeners.entries.map { it.key to it.value }.also { triggerListeners.clear() }
        }
        triggersToCancel.forEach { (sensor, triggerListener) ->
            sensorManager.cancelTriggerSensor(triggerListener, sensor)
        }
        continuousSamplingPeriodsNanos.clear()
        continuousNextDeadlineNanos.clear()
        continuousStartedNanos.clear()
        continuousRawCallbacks.clear()
        continuousRetainedSamples.clear()
    }

    private fun shouldDropContinuous(sensorType: AndroidSensorType, eventTimestampNanos: Long): Boolean {
        val minPeriodNanos = continuousSamplingPeriodsNanos[sensorType] ?: return false
        val decision = continuousThrottleDecision(
            eventTimestampNanos = eventTimestampNanos,
            minPeriodNanos = minPeriodNanos,
            nextDeadlineNanos = continuousNextDeadlineNanos[sensorType],
        )
        decision.nextDeadlineNanos?.let { continuousNextDeadlineNanos[sensorType] = it }
        return !decision.retain
    }

    private fun logRealizedRate(sensorType: AndroidSensorType) {
        val started = continuousStartedNanos[sensorType] ?: return
        val durationNanos = (SystemClock.elapsedRealtimeNanos() - started).coerceAtLeast(1L)
        val rawCallbacks = continuousRawCallbacks[sensorType] ?: 0L
        val retainedSamples = continuousRetainedSamples[sensorType] ?: 0L
        val requestedPeriodNanos = continuousSamplingPeriodsNanos[sensorType] ?: return
        val requestedHz = if (requestedPeriodNanos > 0L) 1_000_000_000.0 / requestedPeriodNanos else 0.0
        val rawHz = rawCallbacks * 1_000_000_000.0 / durationNanos
        val retainedHz = retainedSamples * 1_000_000_000.0 / durationNanos
        Log.i(
            TAG,
            "Sensor ${sensorType.name} requestedHz=${"%.2f".format(Locale.US, requestedHz)} " +
                "rawCallbackHz=${"%.2f".format(Locale.US, rawHz)} " +
                "retainedHz=${"%.2f".format(Locale.US, retainedHz)} " +
                "rawCallbacks=$rawCallbacks retainedSamples=$retainedSamples",
        )
    }

    private fun clearContinuousMetrics(sensorType: AndroidSensorType) {
        continuousSamplingPeriodsNanos.remove(sensorType)
        continuousNextDeadlineNanos.remove(sensorType)
        continuousStartedNanos.remove(sensorType)
        continuousRawCallbacks.remove(sensorType)
        continuousRetainedSamples.remove(sensorType)
    }

    private fun wallClockTimestamp(eventTimestampNanos: Long): OffsetDateTime {
        val elapsedNowNanos = SystemClock.elapsedRealtimeNanos()
        val ageNanos = (elapsedNowNanos - eventTimestampNanos).coerceAtLeast(0L)
        val sampleInstant = Instant.now().minusNanos(ageNanos)
        return OffsetDateTime.ofInstant(sampleInstant, ZoneId.systemDefault())
    }

    private companion object {
        const val TAG = "AndroidSensorGateway"
    }
}

/** Result of applying one callback timestamp to the continuous-sensor phase accumulator. */
internal data class ContinuousThrottleDecision(
    val retain: Boolean,
    val nextDeadlineNanos: Long?,
)

/**
 * Retains callbacks against a fixed requested-rate phase instead of measuring a full period
 * from the last retained callback. The latter ceil-divides a slightly faster raw cadence
 * (for example 6.25 Hz against a requested 5 Hz) and undershoots to roughly 3.13 Hz. This
 * accumulator advances the deadline along its original phase, so early callbacks are dropped
 * without moving the phase and the long-run retained cadence converges on the request.
 *
 * A gap retains only the first callback after the deadline, then advances directly to the
 * first phase deadline after that callback. It never emits a catch-up burst. A `null` deadline
 * is a fresh registration and therefore retains its first callback.
 */
internal fun continuousThrottleDecision(
    eventTimestampNanos: Long,
    minPeriodNanos: Long,
    nextDeadlineNanos: Long?,
): ContinuousThrottleDecision {
    if (minPeriodNanos <= 0L) return ContinuousThrottleDecision(retain = true, nextDeadlineNanos = null)
    if (nextDeadlineNanos != null && eventTimestampNanos < nextDeadlineNanos) {
        return ContinuousThrottleDecision(retain = false, nextDeadlineNanos = nextDeadlineNanos)
    }

    val anchor = nextDeadlineNanos ?: eventTimestampNanos
    val periodsElapsed = (eventTimestampNanos - anchor) / minPeriodNanos
    val nextDeadline = saturatingPhaseAdvance(
        anchorNanos = anchor,
        periods = periodsElapsed + 1L,
        periodNanos = minPeriodNanos,
    )
    return ContinuousThrottleDecision(retain = true, nextDeadlineNanos = nextDeadline)
}

private fun saturatingPhaseAdvance(anchorNanos: Long, periods: Long, periodNanos: Long): Long {
    if (periods <= 0L || anchorNanos > Long.MAX_VALUE - periodNanos) return Long.MAX_VALUE
    val maxPeriods = (Long.MAX_VALUE - anchorNanos) / periodNanos
    return if (periods > maxPeriods) Long.MAX_VALUE else anchorNanos + periods * periodNanos
}

/**
 * Resolves a safe Android batch latency for a duty-cycled registration. Only reserved FIFO
 * capacity is guaranteed to this application; maximum capacity may be shared with other
 * clients. More importantly, a duty-cycle boundary must await `SensorEventListener2.flush`
 * completion before unregistering or residual batched events can be discarded. Chronicle
 * does not yet own that asynchronous completion lifecycle, so production passes
 * [canAwaitFlushCompletion] as `false` and uses immediate delivery. The capacity calculation
 * remains explicit for a future listener that can prove flush completion.
 */
internal fun dutyCycledReportLatencyUs(
    requestedLatencyUs: Int,
    samplingPeriodUs: Int,
    fifoReservedEventCount: Int,
    canAwaitFlushCompletion: Boolean,
): Int {
    if (!canAwaitFlushCompletion) return 0
    if (requestedLatencyUs <= 0 || samplingPeriodUs <= 0 || fifoReservedEventCount <= 0) return 0
    val fifoCapacityUs = samplingPeriodUs.toLong() * fifoReservedEventCount.toLong()
    return minOf(requestedLatencyUs.toLong(), fifoCapacityUs, Int.MAX_VALUE.toLong()).toInt()
}
