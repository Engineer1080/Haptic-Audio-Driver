package had.linux

import java.io.BufferedReader
import java.io.Closeable
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.math.sqrt

internal const val SINK_NAME = "had_output"
private const val SINK_LABEL = "Haptic-Audio-Driver"

internal class PipeWireSink(private val command: (List<String>) -> String = ::runCommand) : Closeable {
    private var moduleId: Int? = null

    fun create() {
        check(moduleId == null)
        val sinks = command(listOf("pactl", "list", "short", "sinks"))
        check(sinks.lineSequence().none { it.split('\t').getOrNull(1) == SINK_NAME }) {
            "The $SINK_NAME sink already exists. Stop the other HAD session before starting this one."
        }
        val loaded = command(listOf(
            "pactl", "load-module", "module-null-sink", "sink_name=$SINK_NAME",
            "sink_properties=device.description=$SINK_LABEL", "rate=$SAMPLE_RATE", "channels=2",
            "channel_map=front-left,front-right"
        ))
        moduleId = checkNotNull(loaded.trim().toIntOrNull()) { "PipeWire did not return a module ID" }
    }

    override fun close() {
        val id = moduleId ?: return
        val modules = command(listOf("pactl", "list", "short", "modules"))
        val ownsModule = modules.lineSequence().map { it.split('\t', limit = 4) }.any {
            it.size >= 3 && it[0].toIntOrNull() == id && it[1] == "module-null-sink" &&
                it[2].split(' ').contains("sink_name=$SINK_NAME")
        }
        if (ownsModule) command(listOf("pactl", "unload-module", id.toString()))
        moduleId = null
    }
}

internal fun captureCommand(): List<String> = listOf(
    "pw-cat", "--record", "--raw", "--target=$SINK_NAME", "--rate=$SAMPLE_RATE", "--channels=2",
    "--format=s16", "--latency=20ms",
    "--properties={\"stream.capture.sink\":true,\"node.dont-fallback\":true,\"node.dont-reconnect\":true,\"node.dont-move\":true}", "-"
)

internal class LinuxSession(private val options: LinuxOptions, private val helper: Path) : Closeable {
    private val sink = PipeWireSink()
    private var capture: Process? = null
    private var actuator: Process? = null
    @Volatile private var closed = false

    fun run() {
        val (recorder, motor, replies) = start()
        val playback = Playback(options.band, options.gain)
        val commands = motor?.outputWriter()
        val origin = System.nanoTime()
        var lastReport = -1000L
        println("Select $SINK_LABEL ($SINK_NAME) in the system audio settings. Ctrl+C stops HAD.")
        while (!closed) {
            val pcm = readPcm(recorder.inputStream) ?: break
            val now = (System.nanoTime() - origin) / 1_000_000L
            if (motor == null) {
                if (now - lastReport >= 1000) {
                    val rms = sqrt(pcm.samples.map { it.toDouble() * it }.average())
                    println("Monitor PCM RMS %.5f".format(java.util.Locale.ROOT, rms))
                    lastReport = now
                }
                continue
            }
            check(motor.isAlive) { "The evdev actuator helper stopped" }
            if (playback.expired(now)) {
                println("The motor session time limit was reached.")
                return
            }
            val effect = playback.next(pcm, now) ?: continue
            checkNotNull(commands).apply {
                write("${effect.durationMs} ${effect.level} ${effect.periodMs}\n")
                flush()
            }
            val response = readReply(checkNotNull(replies))
            check(response == "played" || response == "cooling") { "The evdev effect failed" }
        }
        check(closed) { "PipeWire monitor disconnected" }
    }

    @Synchronized
    private fun start(): Triple<Process, Process?, BufferedReader?> {
        check(!closed)
        val motor = options.device?.let { device ->
            val mode = if (options.band == null) "rumble" else "sine"
            ProcessBuilder(helper.toString(), "run", device.toString(), mode)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start().also { actuator = it }
        }
        val replies = motor?.inputReader()
        if (replies != null) check(readReply(replies) == "ready") { "Cannot initialize the selected evdev actuator" }
        sink.create()
        val recorder = ProcessBuilder(captureCommand())
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        capture = recorder
        return Triple(recorder, motor, replies)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            // Evdev effects are always finite. Closing stdin lets the helper cancel the last effect immediately.
            actuator?.let {
                runCatching { it.outputStream.close() }
                if (!it.waitFor(1, SECONDS)) {
                    it.destroy()
                    if (!it.waitFor(1, SECONDS)) it.destroyForcibly()
                }
            }
        } finally {
            capture?.destroy()
            sink.close()
        }
    }
}

private fun readReply(reader: BufferedReader): String? =
    CompletableFuture.supplyAsync { reader.readLine() }.get(5, SECONDS)

private fun runCommand(arguments: List<String>): String {
    val process = ProcessBuilder(arguments).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    try {
        val output = CompletableFuture.supplyAsync { process.inputReader().use { it.readText() } }
        check(process.waitFor(5, SECONDS)) { "${arguments.take(2).joinToString(" ")} timed out" }
        check(process.exitValue() == 0) { "${arguments.take(2).joinToString(" ")} failed" }
        return output.get(1, SECONDS)
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}
