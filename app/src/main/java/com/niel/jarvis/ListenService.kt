package com.niel.jarvis

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.service.notification.StatusBarNotification
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import kotlin.concurrent.thread

class ListenService : Service() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var speaker: Speaker
    private lateinit var brain: Brain
    private var recognizer: SpeechRecognizer? = null
    private var speaking = false
    private var listeningActive = false
    private var awaiting = false
    private var running = false
    private var wakeLock: PowerManager.WakeLock? = null
    private val seen = HashMap<String, String>()

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            if (!speaking && !brain.busy) {
                thread {
                    val msg = try { brain.proactiveCheck() } catch (e: Exception) { "" }
                    if (msg.isNotEmpty()) {
                        ui.post { if (!speaking && !brain.busy) speakText(msg) }
                    }
                    ui.post { if (!speaking && !brain.busy) brain.runDueRules { speakText(it) } }
                }
            }
            syncDrive()
            ui.postDelayed(this, 30000)
        }
    }

    private fun syncDrive() {
        val on = getSharedPreferences("jarvis", Context.MODE_PRIVATE).getBoolean("drive", false)
        if (on) {
            NotifService.driveListener = { sbn -> ui.post { driveAnnounce(sbn) } }
        } else {
            NotifService.driveListener = null
        }
    }

    private fun driveAnnounce(n: StatusBarNotification) {
        if (NotifService.listener != null) return
        if (n.isOngoing || n.packageName == packageName) return
        if ((n.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val ex = n.notification.extras
        val app = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(n.packageName, 0)).toString()
        } catch (e: Exception) {
            n.packageName
        }
        val title = ex.getCharSequence("android.title")?.toString() ?: ""
        val text = (ex.getCharSequence("android.text")?.toString() ?: "").take(100)
        val line = "$app. $title. $text."
        if (seen[n.key] == line) return
        seen[n.key] = line
        speaker.speak(line, false)
        NotifService.instance?.markRead(n)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        brain = Brain(this) { speakText(it) }
        speaker = Speaker(this, { busySpeaking() }, { doneSpeaking() })
        brain.onSing = { speaker.sing(it) }
        brain.onSpeakIn = { t, tag -> speaker.speakIn(t, tag) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:listen")
            wl.acquire()
            wakeLock = wl
        }
        running = true
        ui.postDelayed({ startListening() }, 1000)
        ui.removeCallbacks(ticker)
        ui.postDelayed(ticker, 5000)
        return START_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("jarvis", "Jarvis listening", NotificationManager.IMPORTANCE_LOW)
        )
        val tap = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, "jarvis")
            .setContentTitle("Jarvis is listening")
            .setContentText("Say Jarvis, then your command")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(tap)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, n)
        }
    }

    private fun speakText(t: String) {
        speaker.speak(t, true)
    }

    private fun busySpeaking() {
        speaking = true
        recognizer?.cancel()
        listeningActive = false
    }

    private fun doneSpeaking() {
        speaking = false
        if (followUp) {
            followUp = false
            followUntil = System.currentTimeMillis() + 9000L
        }
        if (running) ui.postDelayed({ startListening() }, 500)
    }

    private fun restartSoon(ms: Long) {
        listeningActive = false
        ui.postDelayed({ startListening() }, ms)
    }

    private fun startListening() {
        if (!running || speaking || brain.busy || listeningActive) return
        if (MeetingService.recording) { restartSoon(5000); return }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        if (recognizer == null) {
            val r = SpeechRecognizer.createSpeechRecognizer(this)
            r.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onError(error: Int) {
                    when (error) {
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                            recognizer?.cancel()
                            restartSoon(1000)
                        }
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> stopSelf()
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> restartSoon(300)
                        else -> restartSoon(1500)
                    }
                }
                override fun onResults(results: Bundle?) {
                    listeningActive = false
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                    handleHeard(text)
                    restartSoon(400)
                }
            })
            recognizer = r
        }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        Lang.listen(this, i)
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        listeningActive = true
        recognizer?.startListening(i)
    }

    // follow-up window: for a few seconds after a reply, no need to say "Jarvis" again
    private var followUp = false
    private var followUntil = 0L

    private fun runCommand(cmd: String) {
        followUp = true
        brain.ask(cmd) { reply -> speakText(reply) }
    }

    private fun handleHeard(text: String) {
        val t = text.lowercase().trim()
        if (t.isEmpty()) return
        if (awaiting) {
            awaiting = false
            runCommand(text)
            return
        }
        val idx = t.indexOf("jarvis")
        if (idx < 0) {
            if (System.currentTimeMillis() < followUntil) {
                followUntil = 0L
                if (t !in listOf("stop", "thank you", "thanks", "never mind", "okay")) runCommand(text)
            }
            return
        }
        if (t.contains("daddy") && t.contains("home")) {
            speakText("Welcome home, " + brain.title() + ". All systems are online. " + brain.notificationSummary())
            return
        }
        val cmd = t.substring(idx + 6).trim()
        if (cmd.isEmpty()) {
            awaiting = true
            speakText("Yes, " + brain.title() + "?")
        } else {
            runCommand(cmd)
        }
    }

    override fun onDestroy() {
        running = false
        ui.removeCallbacks(ticker)
        NotifService.driveListener = null
        try { wakeLock?.release() } catch (e: Exception) { }
        wakeLock = null
        recognizer?.cancel()
        recognizer?.destroy()
        recognizer = null
        speaker.shutdown()
        super.onDestroy()
    }
}
