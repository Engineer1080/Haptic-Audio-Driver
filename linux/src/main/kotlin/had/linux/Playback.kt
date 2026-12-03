package had.linux

import had.engine.*
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val SAMPLE_RATE = 48_000
internal const val CHUNK_MS = 48
internal const val BURST_MS = 96

internal data class LinuxOptions(val device: Path?, val dryRun: Boolean, val band: FrequencyBand?, val gain: Float) {
    companion object {
        fun parse(args: Array<String>): LinuxOptions {
            var device: Path? = null
            var dryRun = false
            var band: FrequencyBand? = null
            var gain = 0.08f
            val used = mutableSetOf<String>()
            val values = args.iterator()
            fun next(option: String): String {
                require(values.hasNext()) { "$option requires a value" }
                return values.next()
            }
            while (values.hasNext()) {
                val option = values.next()
                require(used.add(option)) { "Duplicate option: $option" }
                when (option) {
                    "--dry-run" -> dryRun = true
                    "--device" -> device = Path.of(next(option))
                    "--gain" -> gain = next(option).toFloat().also {
                        require(it in 0.001f..DriveBudget.MAX_LEVEL) { "Gain must be between 0.001 and 0.20" }
                    }
                    "--sine-band" -> {
                        val parts = next(option).split(':')
                        require(parts.size == 2) { "Expected --sine-band LOW:HIGH in Hz" }
                        band = FrequencyBand(parts[0].toFloat(), parts[1].toFloat())
                        require(band.low >= 50 && band.high <= 250) { "Sine band must be within 50–250 Hz" }
                        require(supportedPeriods(band).size >= 2) { "The band must allow at least two distinct integer periods" }
                    }
                    else -> error("Unknown option: $option (see --help)")
                }
            }
            require((device != null) != dryRun) { "Specify exactly one of --device PATH and --dry-run" }
            require(!dryRun || used.size == 1) { "--dry-run takes no other options" }
            return LinuxOptions(device, dryRun, band, gain)
        }
    }
}

private fun supportedPeriods(band: FrequencyBand) = (4..20).filter { 1000f / it in band.low..band.high }

internal data class EffectRequest(val durationMs: Int, val level: Int, val periodMs: Int)

internal class Playback(private val band: FrequencyBand?, private val gain: Float) {
    private val engine = SignalEngine()
    private val target = MotorTarget(band ?: FrequencyBand(150f, 150f), null)
    private val periods = band?.let(::supportedPeriods).orEmpty()
    private val budget = DriveBudget()
    private var startedMs: Long? = null

    fun expired(nowMs: Long): Boolean =
        startedMs?.let { nowMs - it + BURST_MS >= DriveBudget.MAX_SESSION_MS } ?: false

    fun next(pcm: Pcm, nowMs: Long): EffectRequest? {
        if (expired(nowMs)) return null
        val mapping = if (band == null) Mapping.ENVELOPE else Mapping.SPECTRAL
        val cue = engine.convert(pcm, target, 24, mapping, adaptive = false)
            .cues.maxByOrNull { it.level } ?: return null
        val level = (cue.level * gain * 1000).roundToInt()
        if (level == 0 || !budget.reserve(nowMs, BURST_MS)) return null
        val period = periods.minByOrNull { abs(1000f / it - cue.hz) } ?: 0
        if (startedMs == null) startedMs = nowMs
        return EffectRequest(BURST_MS, level, period)
    }
}

internal fun readPcm(input: InputStream): Pcm? {
    val bytesPerFrame = 4
    val count = SAMPLE_RATE * CHUNK_MS / 1000 * bytesPerFrame
    val bytes = input.readNBytes(count)
    if (bytes.isEmpty()) return null
    require(bytes.size % bytesPerFrame == 0) { "PipeWire returned an incomplete PCM frame" }
    val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val mono = FloatArray(bytes.size / bytesPerFrame) { (pcm.short + pcm.short) / 65_536f }
    return Pcm(mono, SAMPLE_RATE)
}
