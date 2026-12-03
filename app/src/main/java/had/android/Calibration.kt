package had.android

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import had.engine.Cue
import had.engine.DriveBudget
import had.engine.FrequencyBand
import kotlinx.coroutines.*
import kotlin.math.*

internal data class AcousticPoint(val hz: Float, val toneDbOverQuiet: Double, val rmsDbfs: Double, val clipped: Boolean)
internal data class Calibration(val source: String, val points: List<AcousticPoint>) {
    val peakHz get() = points.filter { !it.clipped && it.toneDbOverQuiet >= 6 }.maxByOrNull { it.toneDbOverQuiet }?.hz
}

internal fun sweepFrequencies(band: FrequencyBand): List<Float> =
    (0..6).map { band.at(it / 6.0) }.distinct()

@SuppressLint("MissingPermission")
internal suspend fun calibrate(
    context: Context,
    drive: DriveController,
    gain: Float,
    report: (Calibration) -> Unit
) {
    val capabilities = drive.capabilities
    val band = checkNotNull(capabilities.band)
    check(capabilities.mode == OutputMode.FREQUENCY && gain > 0f)
    val audioManager = context.getSystemService(AudioManager::class.java)
    val rawInput = audioManager.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
    val builtInMic = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        ?: error("No built-in microphone was reported")
    val source = if (rawInput) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION
    val rate = 16_000
    val microphone = buildRecorder(rate) { setAudioSource(source) }
    val durations = capabilities.stepMs
    val steps = minOf(capabilities.batchSize, max(2, 260 / durations))
    val frequencies = sweepFrequencies(band)
    val measurements = mutableListOf<AcousticPoint>()
    try {
        check(microphone.setPreferredDevice(builtInMic)) { "Android did not accept the built-in microphone" }
        microphone.startRecording()
        check(microphone.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Cannot start microphone" }
        for (hz in frequencies) {
            drive.note("Calibrating at ${hz.roundToInt()} Hz")
            withContext(Dispatchers.IO) { readSamples(microphone, rate * 120 / 1000, discardQueued = true) }
            check(microphone.routedDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                "Could not verify the built-in microphone route"
            }
            val quiet = withContext(Dispatchers.IO) { readSamples(microphone, rate * 120 / 1000) }
            val duration = drive.beginBurst(List(steps) { Cue(hz, 1f, durations) }, gain)
            val activeMs = min(duration - durations, 180)
            val active = withContext(Dispatchers.IO) {
                readSamples(microphone, rate * activeMs / 1000, discardQueued = true)
            }
            val trim = min(active.size / 3, rate * durations / 1000)
            val clean = active.copyOfRange(trim, active.size)
            val noise = quiet.takeLast(clean.size).toShortArray()
            val toneDb = 20 * log10(max(1e-5, toneMagnitude(clean, rate, hz)) / max(1e-5, toneMagnitude(noise, rate, hz)))
            val rms = sqrt(clean.map { (it / 32768.0).pow(2) }.average())
            val clipped = clean.any { abs(it.toInt()) >= 32_000 } || noise.any { abs(it.toInt()) >= 32_000 }
            measurements += AcousticPoint(hz, toneDb, 20 * log10(max(1e-5, rms)), clipped)
            report(Calibration(if (rawInput) "Unprocessed mic" else "Voice recognition mic", measurements.toList()))
            delay(duration - activeMs + DriveBudget.COOLDOWN_MS)
        }
    } finally {
        microphone.release()
    }
}

@SuppressLint("MissingPermission")
internal fun buildRecorder(
    rate: Int,
    stereo: Boolean = false,
    configure: AudioRecord.Builder.() -> Unit
): AudioRecord {
    val channels = if (stereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
    val minBuffer = AudioRecord.getMinBufferSize(rate, channels, AudioFormat.ENCODING_PCM_16BIT)
    check(minBuffer > 0) { "Audio recording is unavailable" }
    val record = AudioRecord.Builder()
        .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(channels)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
        .setBufferSizeInBytes(max(minBuffer * 2, rate * if (stereo) 2 else 1))
        .apply(configure).build()
    if (record.state != AudioRecord.STATE_INITIALIZED) {
        record.release()
        error("Audio recording is unavailable")
    }
    return record
}

internal suspend fun readSamples(record: AudioRecord, size: Int, discardQueued: Boolean = false): ShortArray {
    val samples = ShortArray(size)
    if (discardQueued) {
        // Use bounded drains so a busy recorder cannot prevent cancellation.
        for (attempt in 0 until 8) {
            val read = record.read(samples, 0, samples.size, AudioRecord.READ_NON_BLOCKING)
            check(read >= 0) { "AudioRecord read failed ($read)" }
            if (read == 0) break
        }
    }
    return withTimeoutOrNull(1_200) {
        var offset = 0
        while (offset < size) {
            ensureActive()
            val read = record.read(samples, offset, size - offset, AudioRecord.READ_NON_BLOCKING)
            check(read >= 0) { "AudioRecord read failed ($read)" }
            if (read == 0) delay(4) else offset += read
        }
        samples
    } ?: error("No audio samples arrived from AudioRecord")
}

private fun toneMagnitude(samples: ShortArray, rate: Int, hz: Float): Double {
    var real = 0.0
    var imaginary = 0.0
    for (i in samples.indices) {
        val weight = 0.5 - 0.5 * cos(2 * PI * i / samples.lastIndex)
        val phase = 2 * PI * hz * i / rate
        val value = samples[i] * weight / 32768.0
        real += value * cos(phase)
        imaginary += value * sin(phase)
    }
    return 4 * hypot(real, imaginary) / samples.size
}
