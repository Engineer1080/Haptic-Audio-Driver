package had.android

import android.content.Context
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import had.engine.Pcm
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.File
import java.util.UUID

/** Synthesizes to a private, short-lived file. No TextToSpeech.speak call is made. */
internal class SpeechInput(private val context: Context) : Closeable {
    private val ready = CompletableDeferred<Int>()
    private val tts = TextToSpeech(context) { ready.complete(it) }
    private val synthesis = Mutex()

    suspend fun render(text: String): Pcm = synthesis.withLock {
        require(text.isNotBlank())
        check(ready.await() == TextToSpeech.SUCCESS) { "No Android text-to-speech engine is available" }
        val file = File.createTempFile("had-voice-", ".wav", context.cacheDir)
        try {
            val id = UUID.randomUUID().toString()
            val result = CompletableDeferred<Boolean>()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) { if (utteranceId == id) result.complete(true) }
                @Suppress("OVERRIDE_DEPRECATION")
                override fun onError(utteranceId: String?) { if (utteranceId == id) result.complete(false) }
                override fun onError(utteranceId: String?, errorCode: Int) { if (utteranceId == id) result.complete(false) }
                override fun onStop(utteranceId: String?, interrupted: Boolean) { if (utteranceId == id) result.complete(false) }
            })
            check(tts.synthesizeToFile(text, null, file, id) == TextToSpeech.SUCCESS && result.await()) {
                "Speech synthesis failed. Check the system TTS voice and language."
            }
            readPreview(context, Uri.fromFile(file))
        } finally {
            tts.stop()
            tts.setOnUtteranceProgressListener(null)
            file.delete()
        }
    }

    override fun close() { tts.shutdown() }
}
