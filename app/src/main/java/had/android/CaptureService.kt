package had.android

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioPlaybackCaptureConfiguration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.annotation.RequiresApi
import had.engine.DriveBudget
import had.engine.Mapping
import had.engine.Pcm
import had.engine.SignalEngine
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

internal class CaptureService : Service() {
    private val drive get() = (application as HadApplication).drive
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            if (job?.isActive == true) drive.stop()
            stopSelf()
            return START_NOT_STICKY
        }
        if (job?.isActive == true) return START_NOT_STICKY
        if (Build.VERSION.SDK_INT < 29 || intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            job = drive.launch("Capturing permitted media · up to 14 s") { capture(intent) }
            val session = job
            if (session == null) stopSelf(startId)
            else session.invokeOnCompletion { stopSelf() }
        } catch (error: Exception) {
            drive.note(error.message ?: "Could not start playback capture")
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (job?.isActive == true) drive.stop()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Audio capture", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("HAD playback capture")
            .setContentText("Converting permitted media to bounded haptic bursts")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Stop", stop).build())
            .build()
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    @RequiresApi(29)
    private suspend fun capture(intent: Intent) {
        val data = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            else intent.getParcelableExtra<Intent>(EXTRA_DATA)
        val gain = intent.getFloatExtra(EXTRA_GAIN, 0f)
        check(gain in 0.001f..DriveBudget.MAX_LEVEL && drive.capabilities.supportsPreviews)
        val manager = getSystemService(MediaProjectionManager::class.java)
        val projection = checkNotNull(manager.getMediaProjection(intent.getIntExtra(EXTRA_RESULT, 0), checkNotNull(data)))
        val revoked = CompletableDeferred<Unit>()
        val callback = object : MediaProjection.Callback() {
            override fun onStop() { revoked.complete(Unit) }
        }
        try {
            projection.registerCallback(callback, Handler(Looper.getMainLooper()))
            coroutineScope {
                val session = currentCoroutineContext().job
                val watcher = launch {
                    revoked.await()
                    drive.note("Screen capture consent ended")
                    session.cancel()
                }
                try {
                    routeCapture(projection, gain)
                } finally {
                    watcher.cancel()
                }
            }
        } finally {
            projection.unregisterCallback(callback)
            projection.stop()
        }
    }

    @RequiresApi(29)
    private suspend fun routeCapture(projection: MediaProjection, gain: Float) = coroutineScope {
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        val rate = 48_000
        val record = buildRecorder(rate, stereo = true) { setAudioPlaybackCaptureConfig(config) }
        val step = drive.capabilities.stepMs
        val frames = rate * step * minOf(drive.capabilities.batchSize, 10) / 1000
        val chunks = Channel<Pcm>(Channel.CONFLATED)
        try {
            record.startRecording()
            check(record.recordingState == android.media.AudioRecord.RECORDSTATE_RECORDING) { "Could not start playback capture" }
            val producer = launch(Dispatchers.IO) {
                try {
                    while (isActive) {
                        val samples = readSamples(record, frames * 2)
                        val mono = FloatArray(frames) { i -> (samples[2 * i] + samples[2 * i + 1]) / 65_536f }
                        chunks.send(Pcm(mono, rate))
                    }
                } finally {
                    chunks.close()
                }
            }
            try {
                val target = drive.capabilities.target()
                val engine = SignalEngine()
                for (pcm in chunks) {
                    val analysis = withContext(Dispatchers.Default) {
                        val cancellation = currentCoroutineContext()
                        engine.convert(pcm, target, step, Mapping.SPECTRAL, adaptive = true) { cancellation.ensureActive() }
                    }
                    val duration = drive.playBurst(analysis.cues, gain)
                    if (duration > 0) delay(DriveBudget.COOLDOWN_MS)
                }
            } finally {
                withContext(NonCancellable) { producer.cancelAndJoin() }
            }
        } finally {
            record.release()
        }
    }

    companion object {
        private const val CHANNEL_ID = "had_capture"
        private const val ACTION_STOP = "had.android.STOP_CAPTURE"
        private const val EXTRA_DATA = "projection_data"
        private const val EXTRA_RESULT = "projection_result"
        private const val EXTRA_GAIN = "capture_gain"

        fun request(context: Context, resultCode: Int, data: Intent, gain: Float) {
            context.startForegroundService(Intent(context, CaptureService::class.java).apply {
                putExtra(EXTRA_DATA, data)
                putExtra(EXTRA_RESULT, resultCode)
                putExtra(EXTRA_GAIN, gain)
            })
        }
    }
}
