package had.engine

import kotlin.math.*

internal class Spectrum(private val size: Int) {
    fun hz(bin: Int): Double = bin.toDouble() * ANALYSIS_RATE / size

    fun magnitudes(frame: DoubleArray): DoubleArray {
        val real = DoubleArray(size)
        val imag = DoubleArray(size)
        val bits = Integer.numberOfTrailingZeros(size)
        for (i in frame.indices) {
            val window = 0.5 - 0.5 * cos(2 * PI * i / (frame.lastIndex))
            real[Integer.reverse(i) ushr (32 - bits)] = frame[i] * window
        }
        var span = 2
        while (span <= size) {
            for (offset in 0 until span / 2) {
                val angle = -2 * PI * offset / span
                val cosine = cos(angle)
                val sine = sin(angle)
                for (left in offset until size step span) {
                    val right = left + span / 2
                    val re = real[right] * cosine - imag[right] * sine
                    val im = real[right] * sine + imag[right] * cosine
                    real[right] = real[left] - re
                    imag[right] = imag[left] - im
                    real[left] += re
                    imag[left] += im
                }
            }
            span *= 2
        }
        return DoubleArray(size / 2 + 1) { hypot(real[it], imag[it]) }
    }

    fun peak(bins: DoubleArray): Double {
        val low = ceil(80.0 * size / ANALYSIS_RATE).toInt()
        val high = min(bins.lastIndex - 1, (4_000.0 * size / ANALYSIS_RATE).toInt())
        var peak = low
        for (i in low..high) if (bins[i] > bins[peak]) peak = i
        val left = bins[peak - 1]
        val middle = bins[peak]
        val right = bins[peak + 1]
        val curvature = left - 2 * middle + right
        val correction = if (abs(curvature) > 1e-12) (0.5 * (left - right) / curvature).coerceIn(-0.5, 0.5) else 0.0
        return hz(peak) + correction * hz(1)
    }
}

/**
 * Pre-emphasis, Hamming window and regularized Levinson–Durbin LPC adapted from
 * NO SPEAKER by Cody Collier (MIT, see the repository LICENSE).
 * Evaluating the all-pole response on a grid avoids root finding on each Android frame.
 */
internal fun lpc(input: DoubleArray, order: Int): DoubleArray {
    val r = DoubleArray(order + 1) { lag ->
        var sum = 0.0
        for (i in lag until input.size) sum += input[i] * input[i - lag]
        sum
    }
    var a = DoubleArray(order + 1).apply { this[0] = 1.0 }
    var error = r[0] * 1.0001
    for (i in 1..order) {
        if (error <= 1e-12) break
        var residual = r[i]
        for (j in 1 until i) residual += a[j] * r[i - j]
        val reflection = (-residual / error).coerceIn(-0.999, 0.999)
        val next = a.copyOf()
        for (j in 1 until i) next[j] += reflection * a[i - j]
        next[i] = reflection
        a = next
        error *= 1 - reflection * reflection
    }
    return a
}

private const val ORDER = 18
private const val FORMANT_STEP = 25
private const val FIRST_FREQ = 200
private val frequencies = (FIRST_FREQ..3750 step FORMANT_STEP).toList()

private val responseCos = frequencies.map { hz ->
    DoubleArray(ORDER + 1) { cos(2 * PI * hz * it / ANALYSIS_RATE) }
}
private val responseSin = frequencies.map { hz ->
    DoubleArray(ORDER + 1) { sin(2 * PI * hz * it / ANALYSIS_RATE) }
}

internal fun formant(input: DoubleArray, previous: Double?): Double? {
    val emphasized = DoubleArray(input.size) { i ->
        val sample = input[i] - 0.97 * if (i > 0) input[i - 1] else 0.0
        sample * (0.54 - 0.46 * cos(2 * PI * i / input.lastIndex))
    }
    val a = lpc(emphasized, ORDER)
    val gains = DoubleArray(frequencies.size) { i ->
        var real = 0.0
        var imaginary = 0.0
        for (j in a.indices) {
            real += a[j] * responseCos[i][j]
            imaginary += a[j] * responseSin[i][j]
        }
        1 / max(1e-6, hypot(real, imaginary))
    }
    return (1 until gains.lastIndex)
        .filter { gains[it] > gains[it - 1] && gains[it] > gains[it + 1] }
        .maxByOrNull {
            val distance = previous?.let { hz -> abs(ln(frequencies[it] / hz)) } ?: 0.0
            gains[it] / (1 + 0.35 * distance)
        }?.let { frequencies[it].toDouble() }
}
