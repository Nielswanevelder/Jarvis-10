package com.niel.jarvis

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

class Speaker(
    private val ctx: Context,
    private val onBusy: () -> Unit,
    private val onIdle: () -> Unit
) : TextToSpeech.OnInitListener {

    private val ui = Handler(Looper.getMainLooper())
    private val prefs = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
    private val tts = TextToSpeech(ctx, this)
    private var ready = false
    private var player: MediaPlayer? = null
    private val queue = ArrayList<String>()
    private var playing = false
    private var generation = 0

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        tts.language = Locale.UK
        val voices = tts.voices?.filter { it.locale == Locale.UK } ?: emptyList()
        val pick = voices.firstOrNull { it.name.contains("gbb") || it.name.contains("gbd") }
            ?: voices.firstOrNull()
        if (pick != null) tts.voice = pick
        tts.setPitch(0.8f)
        tts.setSpeechRate(0.95f)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                ui.post { finished(utteranceId) }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                ui.post { finished(utteranceId) }
            }
        })
        ready = true
    }

    fun speak(text: String, flush: Boolean) {
        ui.post {
            if (flush) {
                queue.clear()
                stopCurrent()
            }
            queue.add(text)
            if (!playing) {
                onBusy()
                next()
            }
        }
    }

    fun shutdown() {
        stopCurrent()
        queue.clear()
        tts.shutdown()
    }

    private fun stopCurrent() {
        generation++
        playing = false
        tts.stop()
        player?.release()
        player = null
    }

    private fun next() {
        if (queue.isEmpty()) {
            playing = false
            onIdle()
            return
        }
        val t = queue.removeAt(0)
        playing = true
        val gen = generation
        val key = prefs.getString("eleven", "") ?: ""
        if (key.isNotEmpty()) elevenPlay(t, key, gen) else androidPlay(t, gen)
    }

    private fun androidPlay(t: String, gen: Int) {
        if (!ready) {
            ui.postDelayed({ if (gen == generation) androidPlay(t, gen) }, 300)
            return
        }
        tts.speak(t, TextToSpeech.QUEUE_FLUSH, null, "g$gen")
    }

    private fun finished(id: String?) {
        if (id != "g$generation") return
        playing = false
        next()
    }

    private fun elevenPlay(t: String, key: String, gen: Int) {
        thread {
            try {
                val voice = prefs.getString("eleven_voice", "") ?: ""
                val voiceId = if (voice.isEmpty()) "JBFqnCBsd6RMkjVDRZzb" else voice
                val url = "https://api.elevenlabs.io/v1/text-to-speech/" + voiceId + "?output_format=mp3_44100_128"
                val c = URL(url).openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.setRequestProperty("xi-api-key", key)
                c.setRequestProperty("Content-Type", "application/json")
                c.doOutput = true
                c.connectTimeout = 20000
                c.readTimeout = 60000
                val body = JSONObject().put("text", t).put("model_id", "eleven_multilingual_v2").toString()
                c.outputStream.use { it.write(body.toByteArray()) }
                val code = c.responseCode
                if (code !in 200..299) {
                    val err = c.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                    throw Exception("$code ${err.take(120)}")
                }
                val file = File(ctx.cacheDir, "say$gen.mp3")
                c.inputStream.use { input -> file.outputStream().use { out -> input.copyTo(out) } }
                ui.post { playFile(file, gen) }
            } catch (e: Exception) {
                ui.post {
                    Toast.makeText(ctx, "ElevenLabs failed, using phone voice: " + e.message, Toast.LENGTH_LONG).show()
                    if (gen == generation) androidPlay(t, gen)
                }
            }
        }
    }

    private fun playFile(file: File, gen: Int) {
        if (gen != generation) {
            file.delete()
            return
        }
        try {
            val p = MediaPlayer()
            p.setDataSource(file.absolutePath)
            p.setOnCompletionListener { mp ->
                mp.release()
                if (player === mp) player = null
                file.delete()
                if (gen == generation) {
                    playing = false
                    next()
                }
            }
            p.setOnErrorListener { mp, _, _ ->
                mp.release()
                if (player === mp) player = null
                file.delete()
                if (gen == generation) {
                    playing = false
                    next()
                }
                true
            }
            p.prepare()
            player = p
            p.start()
        } catch (e: Exception) {
            file.delete()
            if (gen == generation) {
                playing = false
                next()
            }
        }
    }
}
