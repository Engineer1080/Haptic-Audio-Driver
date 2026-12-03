package had.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import had.engine.*
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.math.*

class MainActivity : ComponentActivity() {
    private val drive get() = (application as HadApplication).drive
    private val speech by lazy { SpeechInput(this) }
    private var speechUsed = false
    private var preview: Job? = null
    private val engine = SignalEngine()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val transparentBars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = transparentBars, navigationBarStyle = transparentBars)
        val caps = drive.capabilities
        Log.i("HAD", "API ${Build.VERSION.SDK_INT} · ${Build.MANUFACTURER} ${Build.MODEL} · $caps")
        setContent { MaterialTheme(colorScheme = HadColors) { Screen() } }
    }

    override fun onStop() {
        if (preview?.isActive == true) drive.stop()
        super.onStop()
    }

    override fun onDestroy() {
        if (speechUsed) speech.close()
        super.onDestroy()
    }

    private fun runPreview(label: String, work: suspend () -> Unit) {
        preview = drive.launch(label, work)
    }

    @Composable
    private fun Screen() {
        val caps = drive.capabilities
        val band = caps.band
        val pitch = caps.mode == OutputMode.FREQUENCY
        var gain by rememberSaveable { mutableFloatStateOf(0.08f) }
        var fraction by rememberSaveable { mutableFloatStateOf(0.5f) }
        val frequency = band?.at(fraction.toDouble()) ?: caps.target().band.low
        var text by rememberSaveable { mutableStateOf("") }
        var file by rememberSaveable { mutableStateOf<String?>(null) }
        var mapping by rememberSaveable { mutableStateOf(Mapping.SPECTRAL) }
        var adaptive by rememberSaveable { mutableStateOf(true) }
        var spectrum by remember { mutableStateOf<List<Float>>(emptyList()) }
        var calibration by remember { mutableStateOf<Calibration?>(null) }
        var details by rememberSaveable { mutableStateOf(false) }
        val busy by drive.busy.collectAsState()
        val status by drive.status.collectAsState()
        val ready = !busy && gain > 0 && caps.supportsPreviews

        suspend fun convert(pcm: Pcm, play: Boolean) {
            drive.note("Analyzing PCM")
            val analysis = withContext(Dispatchers.Default) {
                val cancellation = currentCoroutineContext()
                engine.convert(pcm, caps.target(calibration?.peakHz), caps.stepMs, mapping, adaptive) {
                    cancellation.ensureActive()
                }
            }
            spectrum = analysis.spectrum
            if (play) {
                drive.note("Playing actuator preview")
                drive.play(analysis.cues, gain)
            }
        }

        val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                file = uri.toString()
                spectrum = emptyList()
                runPreview("Decoding audio") { convert(readPreview(this@MainActivity, uri), play = false) }
            }
        }
        val projection = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                try {
                    CaptureService.request(this, result.resultCode, result.data!!, gain)
                } catch (error: Exception) {
                    drive.note(error.message ?: "Playback capture could not start")
                }
            } else drive.note("Playback capture declined")
        }
        fun requestProjection() {
            val manager = getSystemService(MediaProjectionManager::class.java)
            projection.launch(manager.createScreenCaptureIntent())
        }
        val capturePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            if (allowed) requestProjection() else drive.note("Recording permission declined")
        }
        fun startCalibration() {
            calibration = null
            runPreview("Measuring with microphone") { calibrate(this, drive, gain) { calibration = it } }
        }
        val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
            if (allowed) startCalibration() else drive.note("Microphone permission declined")
        }

        Scaffold(
            bottomBar = {
                Surface(color = HadColors.surface, tonalElevation = 4.dp) {
                    Row(
                        Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(status, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Button(onClick = {
                            drive.stop()
                            stopService(Intent(this@MainActivity, CaptureService::class.java))
                        }, enabled = busy) { Text("Stop") }
                    }
                }
            }
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
                Column(
                    Modifier.widthIn(max = 730.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("HAD", style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold)
                        Text("Haptic Audio Driver", style = MaterialTheme.typography.titleLarge)
                        Text(caps.mode.label, color = HadColors.primary, style = MaterialTheme.typography.labelLarge)
                    }
                    Panel("Signal monitor") {
                        Text(if (spectrum.isEmpty()) "Import audio or synthesize text to analyze the input." else "Input spectrum · 80 Hz to 7.5 kHz")
                        SpectrumView(spectrum)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("80 Hz", style = MaterialTheme.typography.labelSmall)
                            Text("7.5 kHz", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    Panel("Generator") {
                        Text(if (pitch) "${frequency.roundToInt()} Hz" else "Device-selected carrier", fontFamily = FontFamily.Monospace)
                        if (pitch && band != null && band.high > band.low) {
                            Slider(fraction, { fraction = it }, enabled = !busy,
                                modifier = Modifier.semantics { contentDescription = "Carrier frequency" })
                        }
                        if (caps.supportsPreviews) {
                            Text("Amplitude limit · ${(gain * 100).roundToInt()}%")
                            Slider(gain, { gain = it }, valueRange = 0f..DriveBudget.MAX_LEVEL, enabled = !busy,
                                modifier = Modifier.semantics { contentDescription = "Motor amplitude" })
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(enabled = ready, onClick = {
                                    runPreview("Playing tone") {
                                        drive.play(List(minOf(caps.batchSize, max(1, 200 / caps.stepMs))) {
                                            Cue(frequency, 1f, caps.stepMs)
                                        }, gain)
                                    }
                                }) { Text(if (pitch) "Play tone" else "Play pulse") }
                                OutlinedButton(enabled = ready && pitch, onClick = {
                                    runPreview("Sweeping frequency") {
                                        for (hz in sweepFrequencies(checkNotNull(band))) {
                                            drive.play(List(minOf(caps.batchSize, max(1, 150 / caps.stepMs))) {
                                                Cue(hz, 1f, caps.stepMs)
                                            }, gain)
                                        }
                                    }
                                }) { Text("Sweep") }
                            }
                            OutlinedButton(enabled = ready, onClick = {
                                runPreview("Playing melody") {
                                    val notes = listOf(0, 4, 7, 9, 7, 4, 0)
                                    val range = caps.target().band
                                    val base = range.at(0.35)
                                    for (note in notes) {
                                        val hz = if (base * 2.0.pow(9 / 12.0) <= range.high) {
                                            range.clamp((base * 2.0.pow(note / 12.0)).toFloat())
                                        } else range.at(note / 9.0)
                                        val level = if (note in listOf(0, 7)) 0.95f else 0.55f
                                        drive.play(List(minOf(caps.batchSize, max(1, (140 + note * 8) / caps.stepMs))) {
                                            Cue(hz, level, caps.stepMs)
                                        }, gain)
                                    }
                                }
                            }) { Text(if (pitch) "Play melody" else "Play rhythm") }
                        } else if (caps.mode == OutputMode.PULSE) {
                            Text("Only an 18 ms system-strength test pulse is available.")
                            OutlinedButton(enabled = !busy, onClick = {
                                runPreview("Testing actuator") { drive.pulse() }
                            }) { Text("Test pulse") }
                        }
                    }
                    Panel("Audio conversion") {
                        if (pitch) {
                            var modes by remember { mutableStateOf(false) }
                            Box {
                                OutlinedButton(enabled = !busy, onClick = { modes = true }) { Text(mapping.label) }
                                DropdownMenu(modes, { modes = false }) {
                                    Mapping.entries.forEach { option ->
                                        DropdownMenuItem(text = { Text(option.label) }, onClick = {
                                            mapping = option
                                            modes = false
                                        })
                                    }
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Resonance adaptation", Modifier.weight(1f))
                                Switch(adaptive, { adaptive = it }, enabled = !busy)
                            }
                        }
                        OutlinedTextField(text, { text = it.take(180) }, modifier = Modifier.fillMaxWidth(),
                            label = { Text("Text to synthesize") }, enabled = !busy, maxLines = 3)
                        OutlinedButton(enabled = ready && text.isNotBlank(), onClick = {
                            val phrase = text.trim()
                            runPreview("Synthesizing speech") {
                                speechUsed = true
                                convert(speech.render(phrase), play = true)
                            }
                        }) { Text("Play synthesized text") }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(enabled = !busy, onClick = { filePicker.launch(arrayOf("audio/*", "application/octet-stream")) }) {
                                Text("Import WAV / MP3")
                            }
                            OutlinedButton(enabled = ready && file != null, onClick = {
                                val uri = checkNotNull(file).toUri()
                                runPreview("Decoding audio") { convert(readPreview(this@MainActivity, uri), play = true) }
                            }) { Text("Play preview") }
                        }
                        Text("Up to 6 seconds of input", style = MaterialTheme.typography.labelMedium)
                    }
                    Panel("Acoustic calibration") {
                        Text("Place the phone on a stable surface and keep its position fixed in a quiet room.")
                        OutlinedButton(enabled = ready && pitch, onClick = {
                            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startCalibration()
                            else micPermission.launch(Manifest.permission.RECORD_AUDIO)
                        }) { Text("Measure with microphone") }
                        calibration?.let { result ->
                            Text(result.source + " · relative on-device readings")
                            result.points.forEach { point ->
                                Text(String.format(Locale.US, "%.0f Hz   %+.1f dB vs quiet   %.1f dBFS%s",
                                    point.hz, point.toneDbOverQuiet, point.rmsDbfs, if (point.clipped) " · clipped" else ""),
                                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                            Text(result.peakHz?.let { "Strongest supported reading at ${it.roundToInt()} Hz" }
                                ?: "No unclipped reading reached +6 dB over quiet")
                        }
                    }
                    Panel("Live audio experiment") {
                        Text("Captures permitted media with Android consent. The source app retains its normal audio output.")
                        OutlinedButton(enabled = ready && Build.VERSION.SDK_INT >= 29, onClick = {
                            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) requestProjection()
                            else capturePermission.launch(Manifest.permission.RECORD_AUDIO)
                        }) { Text("Capture app audio") }
                    }
                    Panel("Hardware capabilities") {
                        Text("${Build.MANUFACTURER} ${Build.MODEL} · Android API ${Build.VERSION.SDK_INT}")
                        Text("Motor: ${if (caps.hasMotor) "present" else "absent"} · amplitude: ${if (caps.amplitude) "supported" else "unavailable"}")
                        Text("OS frequency range: ${band?.let { "${it.low}–${it.high} Hz" } ?: "unavailable"}")
                        Text("OS resonance: ${caps.resonanceHz?.let { "$it Hz" } ?: "unavailable"}")
                        caps.limits?.let { limits ->
                            Text("OS control points: ${limits.minMs}–${limits.maxMs} ms · ${limits.points} points · ${limits.totalMs} ms per effect")
                        }
                        Text("Scheduled preview step: ${caps.stepMs} ms", style = MaterialTheme.typography.labelMedium)
                        TextButton(onClick = { details = !details }) { Text(if (details) "Hide details" else "Show details") }
                        if (details) {
                            Text("OS motor IDs: ${caps.ids.ifEmpty { listOf("unavailable") }.joinToString()}")
                            Text("Primitives: ${caps.primitives}")
                            Text("Effects: ${caps.effects}")
                            Text("HapticGenerator: ${caps.hapticGenerator ?: "unavailable"}")
                            if (caps.response.isEmpty()) Text("OS acceleration profile unavailable")
                            else {
                                Text("OS acceleration profile · Hz / g")
                                Text(caps.response.joinToString("   ") { (hz, g) ->
                                    String.format(Locale.US, "%.0f / %.2f", hz, g)
                                }, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            }
        }
    }
}

private val HadColors = darkColorScheme(
    primary = Color(0xFFAEF5DA), onPrimary = Color(0xFF10372B),
    background = Color(0xFF101416), surface = Color(0xFF192022),
    surfaceVariant = Color(0xFF283234), onSurface = Color(0xFFEDF2EF)
)

@Composable
private fun Panel(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = HadColors.surface)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun SpectrumView(values: List<Float>) {
    Canvas(Modifier.fillMaxWidth().height(100.dp).background(Color(0xFF11191B))
        .semantics { contentDescription = "Logarithmic input spectrum, 80 hertz to 7.5 kilohertz" }) {
        for (line in 1..4) {
            val y = size.height * line / 5
            drawLine(Color(0xFF293638), Offset(0f, y), Offset(size.width, y))
        }
        val bar = size.width / max(values.size, 1)
        values.forEachIndexed { index, value ->
            val height = value * size.height * 0.9f
            drawRect(HadColors.primary, Offset(index * bar + bar * 0.12f, size.height - height),
                Size(bar * 0.76f, height))
        }
    }
}
