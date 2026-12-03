package had.android

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import had.engine.Pcm
import had.engine.PREVIEW_MS
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Reads a bounded WAV (PCM) or MP3 preview without sending audio to an output device. */
internal suspend fun readPreview(context: Context, uri: Uri): Pcm = withContext(Dispatchers.IO) {
    withTimeout(8_000) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) in setOf("audio/raw", "audio/mpeg")
            } ?: error("Choose a PCM WAV or MP3 file")
            extractor.selectTrack(index)
            val format = extractor.getTrackFormat(index)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val pcm = if (mime == "audio/raw") {
                val accumulator = PcmAccumulator(format)
                val bytes = ByteBuffer.allocate(262_144).order(ByteOrder.LITTLE_ENDIAN)
                while (!accumulator.full) {
                    ensureActive()
                    bytes.clear()
                    val count = extractor.readSampleData(bytes, 0)
                    if (count < 0) break
                    bytes.limit(count)
                    accumulator.append(bytes)
                    extractor.advance()
                }
                accumulator.finish()
            } else {
                decodeMp3(extractor, mime, format)
            }
            check(pcm.samples.isNotEmpty()) { "No audio samples found" }
            pcm
        } finally {
            extractor.release()
        }
    }
}

private suspend fun decodeMp3(extractor: MediaExtractor, mime: String, format: MediaFormat): Pcm {
    val codec = MediaCodec.createDecoderByType(mime)
    try {
        codec.configure(format, null, null, 0)
        codec.start()
        var inputEnded = false
        var outputEnded = false
        var accumulator: PcmAccumulator? = null
        val info = MediaCodec.BufferInfo()
        while (!outputEnded && accumulator?.full != true) {
            currentCoroutineContext().ensureActive()
            if (!inputEnded) {
                val id = codec.dequeueInputBuffer(5_000)
                if (id >= 0) {
                    val bytes = checkNotNull(codec.getInputBuffer(id))
                    bytes.clear()
                    val count = extractor.readSampleData(bytes, 0)
                    if (count < 0) {
                        codec.queueInputBuffer(id, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEnded = true
                    } else {
                        codec.queueInputBuffer(id, 0, count, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val id = codec.dequeueOutputBuffer(info, 5_000)
            if (id >= 0) {
                try {
                    if (info.size > 0) {
                        val target = accumulator ?: PcmAccumulator(codec.getOutputFormat(id)).also { accumulator = it }
                        val bytes = checkNotNull(codec.getOutputBuffer(id))
                        bytes.position(info.offset)
                        bytes.limit(info.offset + info.size)
                        target.append(bytes.order(ByteOrder.LITTLE_ENDIAN))
                    }
                    outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                } finally {
                    codec.releaseOutputBuffer(id, false)
                }
            }
        }
        return checkNotNull(accumulator) { "MP3 decoder returned no samples" }.finish()
    } finally {
        codec.release()
    }
}

private class PcmAccumulator(format: MediaFormat) {
    private val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).also { require(it in 1_000..192_000) }
    private val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).also { require(it in 1..8) }
    private val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
        format.getInteger(MediaFormat.KEY_PCM_ENCODING)
    } else AudioFormat.ENCODING_PCM_16BIT
    private val sampleBytes = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
        else -> error("Unsupported WAV encoding")
    }
    private val samples = FloatArray(rate * PREVIEW_MS / 1000)
    private var count = 0
    val full get() = count == samples.size

    fun append(bytes: ByteBuffer) {
        while (!full && bytes.remaining() >= channels * sampleBytes) {
            var sum = 0f
            repeat(channels) {
                val sample = when (encoding) {
                    AudioFormat.ENCODING_PCM_8BIT -> ((bytes.get().toInt() and 255) - 128) / 128f
                    AudioFormat.ENCODING_PCM_16BIT -> bytes.short / 32768f
                    AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                        val low = bytes.get().toInt() and 255
                        val mid = bytes.get().toInt() and 255
                        val high = bytes.get().toInt()
                        ((high shl 16) or (mid shl 8) or low) / 8_388_608f
                    }
                    AudioFormat.ENCODING_PCM_32BIT -> bytes.int / 2_147_483_648f
                    else -> bytes.float
                }
                sum += if (sample.isFinite()) sample.coerceIn(-1f, 1f) else 0f
            }
            samples[count++] = sum / channels
        }
    }

    fun finish() = Pcm(samples.copyOf(count), rate)
}
