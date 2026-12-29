package com.niel.jarvis

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/** Records a meeting, writes it out with Whisper on Groq, then summarises the main points. */
class MeetingService : Service() {
    companion object {
        @Volatile var recording = false
        @Volatile var working = false
        private const val STOP = "com.niel.jarvis.MEETING_STOP"
        private const val CHANNEL = "jarvis_meeting"

        fun start(ctx: Context): String {
            if (recording) return "I am already recording."
            if (working) return "I am still writing up the last meeting."
            if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                return "I need microphone permission first."
            return try {
                ctx.startForegroundService(Intent(ctx, MeetingService::class.java))
                "Recording the meeting. Please let everyone know. Tap Stop in my notification, or type stop recording."
            } catch (e: Exception) {
                "Open the Jarvis app first, then ask me to record."
            }
        }

        fun stop(ctx: Context): String {
            if (!recording) return "I am not recording."
            ctx.startService(Intent(ctx, MeetingService::class.java).setAction(STOP))
            return "Stopped. I will send a notification when the summary is ready."
        }

        fun lastSummary(ctx: Context): String {
            if (recording) return "I am still recording."
            if (working) return "I am still writing it up."
            return ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE).getString("meeting_summary", "")
                ?.takeIf { it.isNotBlank() } ?: "I have no meeting summary yet."
        }
    }

    private var recorder: MediaRecorder? = null
    private var audio: File? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            finishRecording()
            return START_NOT_STICKY
        }
        if (recording) return START_NOT_STICKY
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Meeting recorder", NotificationManager.IMPORTANCE_LOW))
        try {
            val n = note("Jarvis is recording", "Tap Stop when the meeting ends.", true)
            if (Build.VERSION.SDK_INT >= 29) startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(7, n)
            val f = File(filesDir, "meeting.m4a")
            @Suppress("DEPRECATION")
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(16000)
            r.setAudioEncodingBitRate(32000)
            r.setMaxFileSize(24_000_000L) // Groq upload limit, about 100 minutes
            r.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) finishRecording()
            }
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            audio = f
            recording = true
        } catch (e: Exception) {
            recorder?.release()
            recorder = null
            nm.notify(8, note("Recording did not start", e.message ?: "Microphone unavailable.", false))
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun finishRecording() {
        if (!recording) return
        recording = false
        working = true
        val ok = try {
            recorder?.stop()
            true
        } catch (e: Exception) {
            false
        }
        recorder?.release()
        recorder = null
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(7, note("Jarvis", "Writing your meeting summary...", false))
        val f = audio
        thread {
            val prefs = getSharedPreferences("jarvis", Context.MODE_PRIVATE)
            val result = try {
                if (!ok || f == null) throw Exception("the recording was too short")
                val key = prefs.getString("key", "") ?: ""
                if (key.isEmpty()) throw Exception("no Groq key is saved")
                val text = retrying { transcribe(key, f) }
                File(filesDir, "meeting_transcript.txt").writeText(text)
                summarise(key, text)
            } catch (e: Exception) {
                "I could not summarise the meeting: ${e.message?.take(150)}"
            }
            prefs.edit().putString("meeting_summary", result).apply()
            working = false
            nm.notify(8, note("Meeting summary", result, false))
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun note(title: String, text: String, stopButton: Boolean): Notification {
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(text.take(100))
            .setStyle(Notification.BigTextStyle().bigText(text))
        if (stopButton) {
            val pi = PendingIntent.getService(this, 7, Intent(this, MeetingService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
            b.addAction(Notification.Action.Builder(null, "Stop and summarise", pi).build())
            b.setOngoing(true)
        }
        return b.build()
    }

    /** Waits and tries again when Groq says the rate limit is reached. */
    private fun <T> retrying(block: () -> T): T {
        var tries = 0
        while (true) {
            try {
                return block()
            } catch (e: Exception) {
                if (++tries >= 6 || e.message?.startsWith("429") != true) throw e
                Thread.sleep(30_000L)
            }
        }
    }

    private fun read(c: HttpURLConnection): String {
        val code = c.responseCode
        val s = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
        if (code >= 400) throw Exception("$code ${s.take(200)}")
        return s
    }

    private fun post(url: String, key: String, type: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.connectTimeout = 15000
        c.readTimeout = 180000
        c.setRequestProperty("Authorization", "Bearer $key")
        c.setRequestProperty("Content-Type", type)
        return c
    }

    private fun transcribe(key: String, f: File): String {
        val edge = "----jarvis" + System.currentTimeMillis()
        val c = post("https://api.groq.com/openai/v1/audio/transcriptions", key, "multipart/form-data; boundary=$edge")
        c.outputStream.use { out ->
            for ((name, value) in listOf("model" to "whisper-large-v3-turbo", "response_format" to "json"))
                out.write("--$edge\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
            out.write("--$edge\r\nContent-Disposition: form-data; name=\"file\"; filename=\"meeting.m4a\"\r\nContent-Type: audio/mp4\r\n\r\n".toByteArray())
            f.inputStream().use { it.copyTo(out) }
            out.write("\r\n--$edge--\r\n".toByteArray())
        }
        val text = JSONObject(read(c)).optString("text").trim()
        if (text.isEmpty()) throw Exception("I did not hear any speech")
        return text
    }

    private fun ask(key: String, system: String, user: String): String {
        val body = JSONObject()
            .put("model", "openai/gpt-oss-120b")
            .put("max_completion_tokens", 1500)
            .put("reasoning_effort", "low")
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", user)))
        val c = post("https://api.groq.com/openai/v1/chat/completions", key, "application/json")
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        return JSONObject(read(c)).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content").trim()
    }

    private fun summarise(key: String, text: String): String {
        // long meetings are summarised in pieces so they fit within the free limits
        val parts = text.chunked(12000)
        val notes = parts.joinToString("\n") { p ->
            retrying { ask(key, "List the important points, decisions and tasks in this part of a meeting transcript. Be brief. Only use what is in the text.", p) }
        }
        if (parts.size == 1) return notes
        return retrying { ask(key, "Combine these meeting notes into one short summary: main points, decisions, and who must do what.", notes.take(16000)) }
    }
}
