package had.linux

import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

private val helperPath: Path
    get() = Path.of(LinuxSession::class.java.protectionDomain.codeSource.location.toURI())
        .parent.parent.resolve("bin/had-evdev")

fun main(args: Array<String>) {
    if (args.isEmpty() || args.contentEquals(arrayOf("--help"))) {
        println("""
            Haptic Audio Driver for Linux
            had-linux --dry-run
            had-linux --list-devices
            had-linux --device PATH [--gain LEVEL]
            had-linux --device PATH --sine-band LOW:HIGH [--gain LEVEL]
        """.trimIndent())
        return
    }

    try {
        check(System.getProperty("os.name") == "Linux") { "This audio backend requires Linux" }
        if (args.contentEquals(arrayOf("--list-devices"))) {
            val input = Path.of("/dev/input")
            check(Files.isDirectory(input)) { "No /dev/input directory was found" }
            Files.list(input).use { devices ->
                devices.filter { it.fileName.toString().matches(Regex("event[0-9]+")) }
                    .sorted().forEach { path ->
                        val probe = ProcessBuilder(helperPath.toString(), "probe", path.toString()).inheritIO().start()
                        if (!probe.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) probe.destroyForcibly()
                    }
            }
        } else {
            val options = LinuxOptions.parse(args)
            val session = LinuxSession(options, helperPath)
            val shutdown = Thread({
                runCatching { session.close() }.onFailure { System.err.println("HAD cleanup: ${it.message}") }
            }, "had-linux-shutdown")
            val runtime = Runtime.getRuntime()
            runtime.addShutdownHook(shutdown)
            try {
                session.use { it.run() }
            } finally {
                runCatching { runtime.removeShutdownHook(shutdown) }
            }
        }
    } catch (error: Exception) {
        System.err.println("HAD: ${error.message}")
        exitProcess(1)
    }
}
