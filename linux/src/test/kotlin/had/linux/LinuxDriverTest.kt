package had.linux

import had.engine.DriveBudget
import had.engine.FrequencyBand
import had.engine.Pcm
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class LinuxDriverTest {
    @Test fun decodesStereoLittleEndianWithoutClipping() {
        val bytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(Short.MIN_VALUE).putShort(Short.MIN_VALUE)
            .putShort(0).putShort(16384).array()
        val input = ByteArrayInputStream(bytes)
        val pcm = checkNotNull(readPcm(input))
        assertEquals(48_000, pcm.sampleRate)
        assertArrayEquals(floatArrayOf(-1f, 0.25f), pcm.samples, 0f)
        assertNull(readPcm(input))
        assertThrows(IllegalArgumentException::class.java) {
            readPcm(ByteArrayInputStream(ByteArray(3)))
        }
    }

    @Test fun rumbleIsBoundedAndSilenceDoesNotConsumeBudget() {
        val output = Playback(null, 0.20f)
        assertNull(output.next(Pcm(FloatArray(2304), SAMPLE_RATE), 0))
        val first = checkNotNull(output.next(tone(340), 0))
        assertEquals(0, first.periodMs)
        assertTrue(first.level in 1..200)
        assertTrue(first.durationMs <= 100)
        assertNull(output.next(tone(340), first.durationMs + DriveBudget.COOLDOWN_MS - 1))
        assertNotNull(output.next(tone(340), first.durationMs + DriveBudget.COOLDOWN_MS))
        assertNull(output.next(tone(340), DriveBudget.MAX_SESSION_MS))
    }

    @Test fun sinePeriodsStayInsideSelectedBandAndTrackPitch() {
        val band = FrequencyBand(115f, 230f)
        val output = Playback(band, 0.08f)
        val low = checkNotNull(output.next(tone(220), 0))
        val high = checkNotNull(output.next(tone(2000), 500))
        assertTrue(low.periodMs > high.periodMs)
        assertTrue(1000f / low.periodMs in band.low..band.high)
        assertTrue(1000f / high.periodMs in band.low..band.high)
    }

    @Test fun validatesDeviceSelectionGainAndSineBand() {
        val options = LinuxOptions.parse(arrayOf("--device", "/dev/input/event1", "--sine-band", "115:230"))
        assertEquals(FrequencyBand(115f, 230f), options.band)
        for (invalid in listOf(
            arrayOf("--dry-run", "--device", "/dev/input/event1"),
            arrayOf("--device", "/dev/input/event1", "--gain", "NaN"),
            arrayOf("--device", "/dev/input/event1", "--sine-band", "240:249"),
            arrayOf("--device", "/dev/input/event1", "--sine-band", "30:300")
        )) {
            assertThrows(IllegalArgumentException::class.java) { LinuxOptions.parse(invalid) }
        }
        assertTrue(LinuxOptions.parse(arrayOf("--dry-run")).dryRun)
    }

    @Test fun cleansUpOnlyTheOwnedSinkModule() {
        var listedModules = "7\tmodule-alsa-sink\tsink_name=test\n"
        val calls = mutableListOf<List<String>>()
        fun command(args: List<String>): String {
            calls.add(args)
            return when (args[1]) {
                "list" -> if (args.last() == "modules") listedModules else ""
                "load-module" -> "7\n"
                "unload-module" -> ""
                else -> error("Unexpected command")
            }
        }
        PipeWireSink(::command).use { it.create() }
        assertTrue(calls.none { it[1] == "unload-module" })
        listedModules = "7\tmodule-null-sink\tsink_name=had_output channels=2\n"
        PipeWireSink(::command).use { it.create() }
        assertEquals(listOf("pactl", "unload-module", "7"), calls.last())
        val capture = captureCommand()
        assertTrue(capture.contains("--target=had_output"))
        assertTrue(capture.any { it.contains("\"node.dont-fallback\":true") })
    }

    @Test fun rejectsAnExistingSinkWithoutUnloadingIt() {
        PipeWireSink { args ->
            assertEquals(listOf("pactl", "list", "short", "sinks"), args)
            "33\thad_output\tPipeWire\ts16le 2ch 48000Hz\tIDLE\n"
        }.use { sink ->
            assertThrows(IllegalStateException::class.java) { sink.create() }
        }
    }

    private fun tone(hz: Int) = Pcm(
        FloatArray(SAMPLE_RATE * CHUNK_MS / 1000) { (0.25 * sin(2 * PI * hz * it / SAMPLE_RATE)).toFloat() },
        SAMPLE_RATE
    )
}
