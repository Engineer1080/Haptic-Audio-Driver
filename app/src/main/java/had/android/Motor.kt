package had.android

import android.app.Application
import android.content.Context
import android.media.AudioAttributes
import android.media.audiofx.HapticGenerator
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.annotation.RequiresApi
import androidx.core.util.size
import had.engine.Cue
import had.engine.DriveBudget
import had.engine.FrequencyBand
import had.engine.MotorTarget
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

class HadApplication : Application() {
    internal val drive by lazy { DriveController(this) }
}

internal data class EnvelopeLimits(val minMs: Long, val maxMs: Long, val points: Int, val totalMs: Long) {
    val stepMs: Int? = minMs.coerceAtLeast(20L).takeIf {
        it in 20..120 && it <= maxMs && points >= 3 && it * 3 <= minOf(totalMs, DriveBudget.MAX_BURST_MS.toLong())
    }?.toInt()
}

internal enum class OutputMode(val label: String) {
    FREQUENCY("Frequency and amplitude envelope"),
    BASIC("Intensity envelope · pitch unavailable"),
    AMPLITUDE("Amplitude waveform · pitch unavailable"),
    PULSE("Brief system-strength pulse only"),
    NONE("No vibrator detected")
}

internal data class MotorCapabilities(
    val ids: List<Int>,
    val hasMotor: Boolean,
    val amplitude: Boolean,
    val resonanceHz: Float?,
    val band: FrequencyBand?,
    val response: List<Pair<Float, Float>>,
    val limits: EnvelopeLimits?,
    val primitives: String,
    val effects: String,
    val hapticGenerator: Boolean?
) {
    val mode = when {
        !hasMotor -> OutputMode.NONE
        limits?.stepMs != null && band != null -> OutputMode.FREQUENCY
        amplitude -> OutputMode.AMPLITUDE
        limits?.stepMs != null -> OutputMode.BASIC
        else -> OutputMode.PULSE
    }
    val supportsPreviews = mode in listOf(OutputMode.FREQUENCY, OutputMode.BASIC, OutputMode.AMPLITUDE)
    val stepMs = if (mode == OutputMode.FREQUENCY || mode == OutputMode.BASIC) limits!!.stepMs!! else 24
    val batchSize = if (mode == OutputMode.FREQUENCY || mode == OutputMode.BASIC) {
        minOf(limits!!.points - 1, (minOf(limits.totalMs, DriveBudget.MAX_BURST_MS.toLong()) / stepMs).toInt() - 1)
    } else {
        DriveBudget.MAX_BURST_MS / stepMs
    }

    fun target(measuredHz: Float? = null): MotorTarget {
        val center = measuredHz ?: resonanceHz
        return MotorTarget(band ?: FrequencyBand(center ?: 150f, center ?: 150f), center, response)
    }
}

@Suppress("DEPRECATION")
internal class AndroidMotor(context: Context) {
    private val selection = if (Build.VERSION.SDK_INT >= 31) {
        context.getSystemService(VibratorManager::class.java)?.let { manager ->
            val ids = manager.vibratorIds.toList()
            val first = ids.firstOrNull()
            ids to if (first == null) manager.defaultVibrator else manager.getVibrator(first)
        }
    } else null
    private val ids = selection?.first.orEmpty()
    private val vibrator = selection?.second ?: context.getSystemService(Vibrator::class.java)

    val capabilities = readCapabilities()

    private fun readCapabilities(): MotorCapabilities {
        val device = vibrator
        val envelope = if (Build.VERSION.SDK_INT >= 36) device?.let(::envelopeCapabilities) else null
        val primitives = if (Build.VERSION.SDK_INT >= 31 && device != null) {
            val names = listOf("click", "tick", "low tick", "thud", "quick rise", "quick fall", "slow rise", "spin")
            val support = device.arePrimitivesSupported(
                VibrationEffect.Composition.PRIMITIVE_CLICK, VibrationEffect.Composition.PRIMITIVE_TICK,
                VibrationEffect.Composition.PRIMITIVE_LOW_TICK, VibrationEffect.Composition.PRIMITIVE_THUD,
                VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, VibrationEffect.Composition.PRIMITIVE_QUICK_FALL,
                VibrationEffect.Composition.PRIMITIVE_SLOW_RISE, VibrationEffect.Composition.PRIMITIVE_SPIN
            )
            names.zip(support.toList())
                .filter { it.second }.joinToString { it.first }.ifEmpty { "None reported" }
        } else "Unavailable"
        val effects = if (Build.VERSION.SDK_INT >= 30 && device != null) {
            val names = listOf("click", "double click", "tick", "heavy click")
            val supported = device.areEffectsSupported(
                VibrationEffect.EFFECT_CLICK, VibrationEffect.EFFECT_DOUBLE_CLICK,
                VibrationEffect.EFFECT_TICK, VibrationEffect.EFFECT_HEAVY_CLICK
            )
            names.zip(supported.toList()).joinToString { (name, support) ->
                val label = when (support) {
                    Vibrator.VIBRATION_EFFECT_SUPPORT_YES -> "yes"
                    Vibrator.VIBRATION_EFFECT_SUPPORT_NO -> "no"
                    else -> "unknown"
                }
                "$name ($label)"
            }
        } else "Unavailable"
        return MotorCapabilities(
            ids, device?.hasVibrator() == true, device?.hasAmplitudeControl() == true,
            if (Build.VERSION.SDK_INT >= 34) device?.resonantFrequency?.takeIf { it.isFinite() && it > 0 } else null,
            envelope?.first, envelope?.second.orEmpty(), envelope?.third, primitives, effects,
            if (Build.VERSION.SDK_INT >= 31) HapticGenerator.isAvailable() else null
        )
    }

    @RequiresApi(36)
    private fun envelopeCapabilities(device: Vibrator): Triple<FrequencyBand?, List<Pair<Float, Float>>, EnvelopeLimits?> {
        val profile = device.frequencyProfile
        val band = profile?.let {
            if (it.minFrequencyHz > 0 && it.maxFrequencyHz.isFinite() && it.maxFrequencyHz >= it.minFrequencyHz) {
                FrequencyBand(it.minFrequencyHz, it.maxFrequencyHz)
            } else null
        }
        val points = profile?.frequenciesOutputAcceleration
        val response = if (points == null) emptyList() else (0 until points.size).map {
            points.keyAt(it).toFloat() to points.valueAt(it)
        }.filter { it.first > 0 && it.second.isFinite() && it.second >= 0 }
        val limits = if (device.areEnvelopeEffectsSupported()) device.envelopeEffectInfo?.let {
            EnvelopeLimits(it.minControlPointDurationMillis, it.maxControlPointDurationMillis, it.maxSize, it.maxDurationMillis)
        } else null
        return Triple(band, response, limits)
    }

    data class Effect(val vibration: VibrationEffect, val durationMs: Int)

    fun prepare(cues: List<Cue>, gain: Float): Effect {
        require(cues.isNotEmpty() && cues.size <= capabilities.batchSize)
        require(gain in 0f..DriveBudget.MAX_LEVEL)
        val mode = capabilities.mode
        if (Build.VERSION.SDK_INT >= 36 && (mode == OutputMode.FREQUENCY || mode == OutputMode.BASIC)) {
            return prepareEnvelope(cues, gain)
        }
        check(mode == OutputMode.AMPLITUDE)
        val timings = cues.map { it.durationMs.toLong() }.toLongArray()
        val amplitudes = cues.map { (it.level * gain * 255).roundToInt() }.toIntArray()
        return Effect(VibrationEffect.createWaveform(timings, amplitudes, -1), timings.sum().toInt())
    }

    @RequiresApi(36)
    private fun prepareEnvelope(cues: List<Cue>, gain: Float): Effect {
        val step = capabilities.stepMs.toLong()
        val duration = cues.sumOf { it.durationMs.toLong().coerceAtLeast(step) } + step
        val band = capabilities.band
        val effect = if (capabilities.mode == OutputMode.FREQUENCY && band != null) {
            val builder = VibrationEffect.WaveformEnvelopeBuilder().setInitialFrequencyHz(band.clamp(cues.first().hz))
            cues.forEach { builder.addControlPoint(it.level * gain, band.clamp(it.hz), it.durationMs.toLong().coerceAtLeast(step)) }
            builder.addControlPoint(0f, band.clamp(cues.last().hz), step).build()
        } else {
            val builder = VibrationEffect.BasicEnvelopeBuilder().setInitialSharpness(0.5f)
            cues.forEach { builder.addControlPoint(it.level * gain, 0.5f, it.durationMs.toLong().coerceAtLeast(step)) }
            builder.addControlPoint(0f, 0.5f, step).build()
        }
        return Effect(effect, duration.toInt())
    }

    fun play(effect: Effect) {
        check(effect.durationMs in 1..DriveBudget.MAX_BURST_MS)
        if (Build.VERSION.SDK_INT >= 33) {
            vibrator?.vibrate(effect.vibration, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_MEDIA))
        } else {
            vibrator?.vibrate(effect.vibration, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
        }
    }

    fun cancel() { vibrator?.cancel() }
}

/** All session transitions and hardware commands run on the main dispatcher. */
internal class DriveController(context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val motor = AndroidMotor(context)
    private val power = context.getSystemService(PowerManager::class.java)
    private val budget = DriveBudget()
    private val mutableStatus = MutableStateFlow("Ready")
    private val mutableBusy = MutableStateFlow(false)
    val status = mutableStatus.asStateFlow()
    val busy = mutableBusy.asStateFlow()
    val capabilities = motor.capabilities
    private var active: Job? = null

    init {
        if (Build.VERSION.SDK_INT >= 29) power.addThermalStatusListener(context.mainExecutor) { status ->
            if (status >= PowerManager.THERMAL_STATUS_MODERATE && active != null) stop("Stopped by Android thermal status")
        }
    }

    fun note(message: String) { mutableStatus.value = message }

    fun launch(label: String, preview: suspend () -> Unit): Job? {
        if (active != null) return null
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withTimeout(DriveBudget.MAX_SESSION_MS) { preview() }
                note("Finished")
            } catch (_: TimeoutCancellationException) {
                note("Session time limit reached")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                note(error.message ?: "Session failed")
            } finally {
                if (active === coroutineContext.job) {
                    motor.cancel()
                    active = null
                    mutableBusy.value = false
                }
            }
        }
        active = task
        mutableBusy.value = true
        note(label)
        task.start()
        return task
    }

    fun stop(message: String = "Stopped") {
        val previous = active
        active = null
        previous?.cancel()
        motor.cancel()
        mutableBusy.value = false
        note(message)
    }

    suspend fun play(cues: List<Cue>, gain: Float) {
        check(capabilities.supportsPreviews) { "This vibrator cannot play controlled previews" }
        if (gain == 0f) return
        for (batch in cues.chunked(capabilities.batchSize)) {
            if (batch.none { it.level > 0f }) {
                delay(batch.sumOf { it.durationMs.toLong() })
                continue
            }
            playBurst(batch, gain)
            delay(DriveBudget.COOLDOWN_MS)
        }
    }

    suspend fun playBurst(cues: List<Cue>, gain: Float): Int {
        val duration = beginBurst(cues, gain)
        if (duration > 0) delay(duration.toLong())
        return duration
    }

    fun beginBurst(cues: List<Cue>, gain: Float): Int {
        if (cues.isEmpty() || gain == 0f || cues.none { it.level > 0f }) return 0
        val effect = motor.prepare(cues, gain)
        start(effect)
        return effect.durationMs
    }

    suspend fun pulse() {
        check(capabilities.mode == OutputMode.PULSE)
        val duration = 18
        start(AndroidMotor.Effect(VibrationEffect.createOneShot(duration.toLong(), VibrationEffect.DEFAULT_AMPLITUDE), duration))
        delay(duration.toLong())
    }

    private fun start(effect: AndroidMotor.Effect) {
        if (Build.VERSION.SDK_INT >= 29) {
            check(power.currentThermalStatus < PowerManager.THERMAL_STATUS_MODERATE) { "Android reports thermal throttling" }
        }
        val permitted = budget.reserve(SystemClock.elapsedRealtime(), effect.durationMs)
        check(permitted) { "Motor cooling or duty limit reached. Try again after 30 seconds." }
        motor.play(effect)
    }
}
