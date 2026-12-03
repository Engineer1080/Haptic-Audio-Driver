package had.engine

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*
import kotlin.random.Random

class SignalEngineTest {
    private val range = FrequencyBand(115f, 230f)
    private val target = MotorTarget(range, 165f)
    private val engine = SignalEngine()

    @Test fun fftFindsOffBinTone() {
        val fft = Spectrum(1024)
        val frame = DoubleArray(512) { sin(2 * PI * 697 * it / ANALYSIS_RATE) }
        assertEquals(697.0, fft.peak(fft.magnitudes(frame)), 4.0)
    }

    @Test fun lpcFindsSeededResonance() {
        val random = Random(31)
        val hz = 850.0
        val radius = 0.96
        val coefficient = 2 * radius * cos(2 * PI * hz / ANALYSIS_RATE)
        val input = DoubleArray(1_536)
        for (i in 2 until input.size) {
            input[i] = coefficient * input[i - 1] - radius * radius * input[i - 2] + random.nextDouble(-1.0, 1.0)
        }
        val estimate = formant(input.takeLast(512).toDoubleArray(), null)
        assertNotNull(estimate)
        assertEquals(hz, estimate!!, 120.0)
    }

    @Test fun compressesPitchWithoutLeavingBand() {
        fun convert(hz: Int) = engine.convert(tone(hz), target, 24, Mapping.SPECTRAL, false).cues[3].hz
        assertTrue(convert(330) < convert(660))
        assertTrue(convert(660) < convert(1_320))
        assertTrue(convert(1_320) in range.low..range.high)
    }

    @Test fun shiftsFrequencyAndKeepsEnvelopeOnCenter() {
        val pcm = tone(650)
        val shifted = engine.convert(pcm, target, 24, Mapping.SHIFT, false)
        val envelope = engine.convert(pcm, target, 24, Mapping.ENVELOPE, false)
        assertEquals(165f, shifted.cues[4].hz, 4f)
        assertTrue(envelope.cues.all { it.hz == 165f })
    }

    @Test fun adaptationCanUseReportedResponseWithoutBoostingAmplitude() {
        val calibrated = MotorTarget(range, 165f, listOf(160f to 0.2f, 175f to 1f, 220f to 0.1f))
        val pcm = tone(650)
        val baseline = engine.convert(pcm, calibrated, 24, Mapping.ENVELOPE, false).cues[3]
        val adapted = engine.convert(pcm, calibrated, 24, Mapping.ENVELOPE, true).cues[3]
        assertEquals(175f, adapted.hz, 0f)
        assertEquals(baseline.level, adapted.level, 0f)
    }

    @Test fun handlesSilenceAndNonFiniteInputs() {
        val pcm = Pcm(FloatArray(16_000) { Float.NaN }, 16_000)
        for (mapping in Mapping.entries) {
            val result = engine.convert(pcm, target, 24, mapping, true)
            assertTrue(result.cues.all { it.level == 0f && it.hz in range.low..range.high })
            assertTrue(result.spectrum.all { it == 0f })
            assertEquals(1000, result.cues.sumOf { it.durationMs })
        }
        assertTrue(engine.convert(Pcm(FloatArray(0), 16_000), target, 24, Mapping.FORMANT, true).cues.isEmpty())
    }

    @Test fun resamplesAndBoundsPreview() {
        val pcm = tone(400, durationMs = PREVIEW_MS + 800, rate = 48_000)
        val result = engine.convert(pcm, target, 24, Mapping.SPECTRAL, true)
        assertEquals(PREVIEW_MS, result.cues.sumOf { it.durationMs })
        assertTrue(result.cues.all { it.hz in range.low..range.high && it.level in 0f..1f })
        assertTrue(result.spectrum.max() > 0.99f)
    }

    @Test fun canCancelFrameProcessing() {
        var frames = 0
        assertThrows(InterruptedException::class.java) {
            engine.convert(tone(220), target, 24, Mapping.FORMANT, false) {
                if (++frames == 3) throw InterruptedException()
            }
        }
        assertEquals(3, frames)
    }

    @Test fun benchmarkMappingOnIdenticalSyntheticInput() {
        val pcm = Pcm(FloatArray(ANALYSIS_RATE * 3) { i ->
            val t = i.toDouble() / ANALYSIS_RATE
            val f = listOf(220, 500, 1050, 2300)[i / 12_000]
            (0.25 * sin(2 * PI * f * t) + 0.12 * sin(2 * PI * f * 2 * t)).toFloat()
        }, ANALYSIS_RATE)
        for (mapping in Mapping.entries) {
            repeat(4) { engine.convert(pcm, target, 24, mapping, false) }
            val times = List(7) {
                val start = System.nanoTime()
                engine.convert(pcm, target, 24, mapping, false)
                (System.nanoTime() - start) / 1_000_000.0
            }.sorted()
            val cues = engine.convert(pcm, target, 24, mapping, false).cues
            val centers = (0..3).map { segment -> cues[segment * 31 + 12].hz.roundToInt() }
            println("${mapping.name}: CPU median %.2f ms, commanded Hz %s".format(java.util.Locale.US, times[3], centers))
            assertEquals(3_000, cues.sumOf { it.durationMs })
        }
    }

    private fun tone(hz: Int, durationMs: Int = 500, rate: Int = ANALYSIS_RATE) =
        Pcm(FloatArray(rate * durationMs / 1000) { (0.3 * sin(2 * PI * hz * it / rate)).toFloat() }, rate)
}
