package had.engine

import kotlin.math.*

const val ANALYSIS_RATE = 16_000
const val PREVIEW_MS = 6_000

data class Pcm(val samples: FloatArray, val sampleRate: Int) {
    init { require(sampleRate > 0) }
}

data class FrequencyBand(val low: Float, val high: Float) {
    init { require(low.isFinite() && high.isFinite() && low > 0 && high >= low) }

    fun at(fraction: Double): Float =
        (low * (high.toDouble() / low).pow(fraction.coerceIn(0.0, 1.0))).toFloat()

    fun clamp(hz: Float): Float = hz.coerceIn(low, high)
}

data class Cue(val hz: Float, val level: Float, val durationMs: Int) {
    init {
        require(hz.isFinite() && hz > 0)
        require(level in 0f..1f && durationMs > 0)
    }
}

enum class Mapping(val label: String) {
    ENVELOPE("Amplitude only"),
    SPECTRAL("FFT · frequency compression"),
    SHIFT("FFT · frequency shift"),
    FORMANT("LPC · formants")
}

data class MotorTarget(
    val band: FrequencyBand,
    val resonanceHz: Float?,
    val response: List<Pair<Float, Float>> = emptyList()
)

data class Analysis(val cues: List<Cue>, val spectrum: List<Float>)

/**
 * The caller supplies mono PCM and the motor's command band. The returned timeline contains one
 * carrier per frame so it can also target actuators that expose only a single instantaneous frequency.
 */
class SignalEngine {
    fun convert(
        pcm: Pcm,
        target: MotorTarget,
        hopMs: Int,
        mapping: Mapping,
        adaptive: Boolean,
        checkCancelled: () -> Unit = {}
    ): Analysis {
        require(hopMs in 10..120)
        val samples = resample(pcm)
        val fft = Spectrum(1024)
        val window = 512
        val hop = ANALYSIS_RATE * hopMs / 1000
        val maximumSpectrum = FloatArray(32)
        val center = target.band.clamp(target.resonanceHz ?: target.band.at(0.5))
        val responsePeak = target.response.maxOfOrNull { it.second } ?: 0f
        var previousLevel = 0f
        var previousFormant: Double? = null
        val cues = ArrayList<Cue>()
        for (start in samples.indices step hop) {
            checkCancelled()
            val length = min(window, samples.size - start)
            val frame = DoubleArray(window) { if (it < length) samples[start + it].toDouble() else 0.0 }
            val mean = frame.sum() / length
            var energy = 0.0
            for (i in 0 until length) {
                frame[i] -= mean
                energy += frame[i] * frame[i]
            }
            val rms = sqrt(energy / length)
            val bins = fft.magnitudes(frame)
            for (bin in 1 until bins.size) {
                val hz = fft.hz(bin)
                if (hz in 80.0..7_500.0) {
                    val band = (ln(hz / 80) / ln(7_500.0 / 80) * maximumSpectrum.size)
                        .toInt().coerceIn(maximumSpectrum.indices)
                    maximumSpectrum[band] = max(maximumSpectrum[band], bins[bin].toFloat())
                }
            }

            val peakHz = fft.peak(bins)
            val sourceHz = if (mapping == Mapping.FORMANT && rms > NOISE_FLOOR) {
                formant(frame, previousFormant)?.also { previousFormant = it } ?: peakHz
            } else {
                peakHz
            }
            val hz = when (mapping) {
                Mapping.ENVELOPE -> center
                Mapping.SHIFT -> target.band.clamp((center + sourceHz - 650.0).toFloat())
                Mapping.SPECTRAL, Mapping.FORMANT -> target.band.at(ln(sourceHz / 90.0) / ln(4_000.0 / 90))
            }
            val optimizedHz = if (adaptive) optimize(hz, target, center, responsePeak) else hz
            // A soft knee preserves quieter transients without normalizing noise to full strength.
            val level = if (rms <= NOISE_FLOOR) 0f else {
                (((rms - NOISE_FLOOR) / 0.4).coerceIn(0.0, 1.0).pow(0.52)).toFloat()
            }
            val shaped = if (level == 0f) 0f else max(level, previousLevel * 0.42f)
            previousLevel = shaped
            val remainingMs = ceil((samples.size - start) * 1000.0 / ANALYSIS_RATE).toInt()
            cues += Cue(optimizedHz, shaped, min(hopMs, remainingMs))
        }
        val peak = maximumSpectrum.maxOrNull() ?: 0f
        val display = maximumSpectrum.map { magnitude ->
            if (peak <= 1e-8f) 0f else ((20 * log10(max(magnitude / peak, 0.001f)) + 60) / 60)
                .coerceIn(0f, 1f)
        }
        return Analysis(cues, display)
    }

    private fun optimize(hz: Float, target: MotorTarget, center: Float, peak: Float): Float {
        if (peak <= 0f) return target.band.clamp(hz * 0.85f + center * 0.15f)
        val nearby = target.response.filter {
            it.first in target.band.low..target.band.high && abs(ln(it.first / hz)) < 0.12
        }
        return nearby.maxByOrNull {
            it.second / peak - 2f * abs(ln(it.first / hz)) - 0.2f * abs(ln(it.first / center))
        }?.first ?: hz
    }

    private fun resample(pcm: Pcm): FloatArray {
        val scale = pcm.sampleRate.toDouble() / ANALYSIS_RATE
        val length = min(ANALYSIS_RATE * PREVIEW_MS / 1000, ceil(pcm.samples.size / scale).toInt())
        // Box prefilter for downsampling, linear interpolation for lower rates.
        return FloatArray(length) { i ->
            val start = i * scale
            fun sample(index: Int): Float =
                pcm.samples[index.coerceIn(pcm.samples.indices)].let { if (it.isFinite()) it.coerceIn(-1f, 1f) else 0f }
            if (scale <= 1) {
                val base = start.toInt()
                val fraction = (start - base).toFloat()
                sample(base) * (1 - fraction) + sample(base + 1) * fraction
            } else {
                val end = min(start + scale, pcm.samples.size.toDouble())
                var value = 0.0
                for (j in start.toInt() until ceil(end).toInt()) {
                    value += sample(j) * (min(end, j + 1.0) - max(start, j.toDouble()))
                }
                (value / (end - start)).toFloat()
            }
        }
    }

    private companion object {
        const val NOISE_FLOOR = 0.003
    }
}
