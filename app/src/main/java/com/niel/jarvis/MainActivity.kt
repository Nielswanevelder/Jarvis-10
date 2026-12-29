package com.niel.jarvis

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.service.notification.StatusBarNotification
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telephony.SmsManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var speaker: Speaker
    private lateinit var logBox: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private val ui = Handler(Looper.getMainLooper())
    private val history = JSONArray()
    private var model: String? = null
    private var busy = false
    private var recognizer: SpeechRecognizer? = null
    private var alwaysOn = false
    private var speaking = false
    private var awaitingCommand = false
    private var listeningActive = false
    private lateinit var alwaysBtn: Button
    private lateinit var bgBtn: Button
    private lateinit var brain: Brain
    private var chessDialog: android.app.Dialog? = null
    private var chessView: ChessView? = null
    private var chessStatus: TextView? = null
    private var chessCoach: TextView? = null
    private var pendingUri: Uri? = null
    private var pendingQ = ""
    private val prefs by lazy { getSharedPreferences("jarvis", Context.MODE_PRIVATE) }

    private val persona = "You are Jarvis, a polite British butler style assistant. Reply in one to three short sentences. Use your tools to open apps, call, text, send WhatsApp messages and set timers."

    private fun px(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        brain = Brain(this) { reply(it) }
        speaker = Speaker(this, { pauseListening() }, { doneSpeaking() })
        brain.onChessOpen = { openChess() }
        brain.onChessChanged = { refreshChess() }
        brain.onSing = { lines ->
            addMsg(lines.joinToString("\n"), false)
            speaker.sing(lines)
        }
        brain.onSpeakIn = { text, tag ->
            addMsg(text, false)
            speaker.speakIn(text, tag)
        }
        ui.postDelayed({ readNotifications() }, 1500)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(0xFF060D16.toInt())
        root.setPadding(px(12), px(12), px(12), px(12))
        root.fitsSystemWindows = true

        val title = TextView(this)
        title.text = "J A R V I S"
        title.setTextColor(0xFF27C4FF.toInt())
        title.textSize = 16f
        title.gravity = Gravity.CENTER
        title.typeface = Typeface.DEFAULT_BOLD
        root.addView(title, LinearLayout.LayoutParams(-1, -2))

        scroll = ScrollView(this)
        logBox = LinearLayout(this)
        logBox.orientation = LinearLayout.VERTICAL
        scroll.addView(logBox, FrameLayout.LayoutParams(-1, -2))
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val mic = Button(this)
        mic.text = "Tap to talk"
        mic.setOnClickListener { listen() }
        root.addView(mic, LinearLayout.LayoutParams(-1, px(64)))

        alwaysOn = prefs.getBoolean("always", false)
        alwaysBtn = Button(this)
        alwaysBtn.text = if (alwaysOn) "Always listening: ON (say Jarvis)" else "Always listening: OFF"
        alwaysBtn.setOnClickListener { setAlways(!alwaysOn) }
        root.addView(alwaysBtn, LinearLayout.LayoutParams(-1, -2))

        bgBtn = Button(this)
        bgBtn.text = if (prefs.getBoolean("bg", false)) "Background mode: ON" else "Background mode: OFF"
        bgBtn.setOnClickListener { setBackground(!prefs.getBoolean("bg", false)) }
        root.addView(bgBtn, LinearLayout.LayoutParams(-1, -2))

        val tradeBtn = Button(this)
        tradeBtn.text = "Trading keys (practice account)"
        tradeBtn.setOnClickListener { promptTradeKeys() }
        root.addView(tradeBtn, LinearLayout.LayoutParams(-1, -2))

        val chessBtn = Button(this)
        chessBtn.text = "Chess"
        chessBtn.setOnClickListener { openChess() }
        root.addView(chessBtn, LinearLayout.LayoutParams(-1, -2))

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        input = EditText(this)
        input.hint = "Or type here"
        input.setTextColor(Color.WHITE)
        input.setHintTextColor(Color.GRAY)
        input.setSingleLine(true)
        input.imeOptions = EditorInfo.IME_ACTION_SEND
        input.setOnEditorActionListener { _, a, _ ->
            if (a == EditorInfo.IME_ACTION_SEND) { send(); true } else false
        }
        row.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        val keyBtn = Button(this)
        keyBtn.text = "Key"
        keyBtn.setOnClickListener { promptKey(null) }
        row.addView(keyBtn, LinearLayout.LayoutParams(-2, -2))
        val voiceBtn = Button(this)
        voiceBtn.text = "Voice"
        voiceBtn.setOnClickListener { promptVoiceKey() }
        row.addView(voiceBtn, LinearLayout.LayoutParams(-2, -2))
        root.addView(row, LinearLayout.LayoutParams(-1, -2))

        setContentView(root)
        requestPermissions(
            arrayOf(
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.CALL_PHONE,
                Manifest.permission.SEND_SMS,
                Manifest.permission.RECEIVE_SMS,
                Manifest.permission.READ_SMS,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.READ_CALENDAR,
                Manifest.permission.ANSWER_PHONE_CALLS,
                Manifest.permission.READ_CALL_LOG
            ), 2
        )
        askNotificationAccess()
        brain.onHistoryCleared = { logBox.removeAllViews() }
        val saved = brain.savedMessages()
        for (p in saved) addMsg(p.second, p.first)
        if (saved.isEmpty()) addMsg("Good day. How may I help?", false)
        if (!brain.hasGender()) ui.postDelayed({ askGender() }, 1500)
        handleLaunch(intent)
    }

    override fun onDestroy() {
        stopAlways()
        speaker.shutdown()
        super.onDestroy()
    }

    private fun speak(t: String) {
        speaker.speak(t, true)
    }

    private fun addMsg(text: String, me: Boolean): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 16f
        tv.setTextColor(0xFFDFF3FF.toInt())
        tv.setPadding(px(12), px(8), px(12), px(8))
        tv.maxWidth = (resources.displayMetrics.widthPixels * 0.85).toInt()
        val bg = GradientDrawable()
        bg.cornerRadius = px(14).toFloat()
        bg.setColor(if (me) 0xFF12324A.toInt() else 0xFF0F1D2C.toInt())
        tv.background = bg
        val lp = LinearLayout.LayoutParams(-2, -2)
        lp.gravity = if (me) Gravity.END else Gravity.START
        lp.setMargins(0, px(5), 0, px(5))
        logBox.addView(tv, lp)
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        return tv
    }

    private fun send() {
        val t = input.text.toString().trim()
        if (t.isNotEmpty()) {
            input.setText("")
            ask(t)
        }
    }

    private fun listen() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        i.putExtra(RecognizerIntent.EXTRA_PROMPT, "Listening")
        try {
            startActivityForResult(i, 1)
        } catch (e: Exception) {
            Toast.makeText(this, "Voice input is not available. Type instead.", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) {
            val said = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!said.isNullOrBlank()) ask(said)
        }
        if (requestCode == 5) {
            val uri = pendingUri
            pendingUri = null
            if (uri != null) {
                var bytes: ByteArray? = null
                if (resultCode == RESULT_OK) {
                    bytes = try { contentResolver.openInputStream(uri)?.use { it.readBytes() } } catch (e: Exception) { null }
                }
                try { contentResolver.delete(uri, null, null) } catch (e: Exception) { }
                if (bytes != null && bytes.isNotEmpty()) {
                    addMsg("(photo taken)", true)
                    brain.describePhoto(bytes, pendingQ) { reply(it) }
                } else if (resultCode == RESULT_OK) {
                    reply("I could not read the photo.")
                }
            }
        }
    }

    private fun launchCamera(question: String) {
        val values = ContentValues()
        values.put(MediaStore.Images.Media.DISPLAY_NAME, "jarvis_" + System.currentTimeMillis() + ".jpg")
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri == null) {
            reply("I could not prepare the camera.")
            return
        }
        pendingUri = uri
        pendingQ = question
        val i = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
        i.putExtra(MediaStore.EXTRA_OUTPUT, uri)
        try {
            startActivityForResult(i, 5)
        } catch (e: Exception) {
            pendingUri = null
            reply("I could not open the camera.")
        }
    }

    private fun promptKey(after: (() -> Unit)?) {
        val et = EditText(this)
        et.hint = "gsk_..."
        et.setSingleLine(true)
        AlertDialog.Builder(this)
            .setTitle("Groq API key")
            .setMessage("Stored only on this phone.")
            .setView(et)
            .setPositiveButton("Save") { _, _ ->
                val k = et.text.toString().trim()
                if (k.isNotEmpty()) {
                    prefs.edit().putString("key", k).apply()
                    brain.resetModel()
                    after?.invoke()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptVoiceKey() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(px(20), px(8), px(20), 0)
        val keyEt = EditText(this)
        keyEt.hint = "ElevenLabs key (leave empty to keep the current one)"
        keyEt.setSingleLine(true)
        val idEt = EditText(this)
        idEt.hint = "Voice ID (optional)"
        idEt.setSingleLine(true)
        idEt.setText(prefs.getString("eleven_voice", "") ?: "")
        box.addView(keyEt)
        box.addView(idEt)
        AlertDialog.Builder(this)
            .setTitle("ElevenLabs voice")
            .setMessage("Stored only on this phone.")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val k = keyEt.text.toString().trim()
                val v = idEt.text.toString().trim()
                val e = prefs.edit()
                if (k.isNotEmpty()) e.putString("eleven", k)
                if (v.isEmpty()) e.remove("eleven_voice") else e.putString("eleven_voice", v)
                e.apply()
            }
            .setNeutralButton("Phone voice") { _, _ ->
                prefs.edit().remove("eleven").apply()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptTradeKeys() {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(px(20), px(8), px(20), 0)
        val idEt = EditText(this)
        idEt.hint = "Alpaca paper key ID"
        idEt.setSingleLine(true)
        val secEt = EditText(this)
        secEt.hint = "Alpaca paper secret key"
        secEt.setSingleLine(true)
        box.addView(idEt)
        box.addView(secEt)
        AlertDialog.Builder(this)
            .setTitle("Practice trading keys")
            .setMessage("Use the keys from your Alpaca PAPER trading account only. Stored only on this phone.")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val a = idEt.text.toString().trim()
                val b = secEt.text.toString().trim()
                if (a.isNotEmpty() && b.isNotEmpty()) {
                    prefs.edit().putString("alpaca_id", a).putString("alpaca_secret", b).apply()
                }
            }
            .setNeutralButton("Remove keys") { _, _ ->
                prefs.edit().remove("alpaca_id").remove("alpaca_secret").apply()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleLaunch(intent)
    }

    private fun handleLaunch(intent: Intent?) {
        if (intent?.action == "com.niel.jarvis.TALK") {
            ui.postDelayed({ listen() }, 800)
        }
    }

    private fun openChess() {
        if (chessDialog?.isShowing == true) {
            refreshChess()
            return
        }
        val g = ChessGame.shared
        val d = android.app.Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setBackgroundColor(0xFF060D16.toInt())
        col.setPadding(px(8), px(24), px(8), px(8))

        val status = TextView(this)
        status.textSize = 16f
        status.setTextColor(0xFF27C4FF.toInt())
        status.gravity = Gravity.CENTER
        col.addView(status, LinearLayout.LayoutParams(-1, -2))

        val view = ChessView(this, g) { m -> humanMoved(m) }
        col.addView(view, LinearLayout.LayoutParams(-1, -2))

        val coach = TextView(this)
        coach.textSize = 14f
        coach.setTextColor(0xFFDFF3FF.toInt())
        coach.setPadding(px(8), px(8), px(8), px(8))
        val sc = ScrollView(this)
        sc.addView(coach)
        col.addView(sc, LinearLayout.LayoutParams(-1, 0, 1f))

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        fun btn(label: String, action: () -> Unit): Button {
            val bt = Button(this)
            bt.text = label
            bt.textSize = 11f
            bt.setOnClickListener { action() }
            return bt
        }
        row.addView(btn("New") { chessNewDialog() }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(btn("Undo") { chessUndoUi() }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(btn("Hint") { chessHintUi() }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(btn("Teach") { chessTeach() }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(btn("Flip") {
            val v = chessView
            if (v != null) {
                v.flipped = !v.flipped
                v.invalidate()
            }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(btn("Close") { chessDialog?.dismiss() }, LinearLayout.LayoutParams(0, -2, 1f))
        col.addView(row, LinearLayout.LayoutParams(-1, -2))

        d.setContentView(col)
        d.setOnDismissListener {
            chessDialog = null
            chessView = null
        }
        chessDialog = d
        chessView = view
        chessStatus = status
        chessCoach = coach
        view.flipped = g.vsComputer && !g.humanWhite
        d.show()
        refreshChess()
    }

    private fun refreshChess() {
        val v = chessView ?: return
        val g = ChessGame.shared
        v.selected = -1
        v.targets = emptyList()
        v.invalidate()
        val st = g.status()
        val turn = if (g.white) "White" else "Black"
        chessStatus?.text = when {
            st.isNotEmpty() && st != "Check." -> st
            g.vsComputer && g.white != g.humanWhite -> "Jarvis is thinking..."
            else -> turn + " to move" + (if (st == "Check.") " (check)" else "") +
                (if (g.vsComputer) " - you are " + (if (g.humanWhite) "white" else "black") else "")
        }
    }

    private fun humanMoved(m: Move) {
        val g = ChessGame.shared
        if (!g.play(m)) return
        chessCoach?.text = ""
        refreshChess()
        val st = g.status()
        if (st.isNotEmpty() && st != "Check.") {
            speak(st)
            return
        }
        if (g.vsComputer) engineReply()
    }

    private fun engineReply() {
        val g = ChessGame.shared
        val n = g.plies()
        refreshChess()
        Thread {
            val r = g.bestMove(g.level)
            ui.post {
                if (r != null && g.plies() == n && g.vsComputer && g.white != g.humanWhite && !g.isOver()) {
                    g.play(r)
                    chessView?.hint = null
                    refreshChess()
                    val st = g.status()
                    val extra = if (st.isNotEmpty() && st != "Check.") " $st" else ""
                    speak("I play " + g.lastSpoken() + "." + extra)
                }
            }
        }.start()
    }

    private fun chessNewDialog() {
        val items = arrayOf(
            "Easy - I play white", "Medium - I play white", "Hard - I play white",
            "Easy - I play black", "Medium - I play black", "Hard - I play black",
            "Two players on this phone"
        )
        AlertDialog.Builder(this)
            .setTitle("New chess game")
            .setItems(items) { _, which ->
                val g = ChessGame.shared
                g.reset()
                if (which == 6) {
                    g.vsComputer = false
                    g.humanWhite = true
                } else {
                    g.vsComputer = true
                    g.level = (which % 3) + 1
                    g.humanWhite = which < 3
                }
                chessView?.flipped = g.vsComputer && !g.humanWhite
                chessView?.hint = null
                chessCoach?.text = ""
                refreshChess()
                if (g.vsComputer && !g.humanWhite) engineReply()
            }
            .show()
    }

    private fun chessUndoUi() {
        val g = ChessGame.shared
        if (g.plies() == 0) return
        g.undo()
        if (g.vsComputer && g.white != g.humanWhite && g.plies() > 0) g.undo()
        chessView?.hint = null
        chessCoach?.text = ""
        refreshChess()
    }

    private fun chessHintUi() {
        val g = ChessGame.shared
        if (g.isOver()) return
        chessStatus?.text = "Thinking..."
        Thread {
            val r = g.bestWithScore(3)
            ui.post {
                val m = r.first
                if (m != null) {
                    val s = g.sanOf(m)
                    chessCoach?.text = "Hint: $s"
                    speak("I would play $s.")
                }
                refreshChess()
                chessView?.hint = m
                chessView?.invalidate()
            }
        }.start()
    }

    private fun chessTeach() {
        val g = ChessGame.shared
        chessCoach?.text = "Jarvis is studying the board..."
        Thread {
            val facts = g.coachContext()
            ui.post {
                if (brain.busy) {
                    chessCoach?.text = "One moment, I am still busy."
                    return@post
                }
                val prompt = "You are Jarvis, a friendly chess coach. Use ONLY the facts below and do not invent moves. " +
                    "Explain the position in simple words, explain the idea behind the engine's best move, " +
                    "and give one tip for the next move. Keep it under 90 words.\n" + facts
                brain.ask(prompt) { reply ->
                    chessCoach?.text = reply
                    speak(reply)
                }
            }
        }.start()
    }

    private fun askGender() {
        AlertDialog.Builder(this)
            .setTitle("How should Jarvis address you?")
            .setCancelable(false)
            .setItems(arrayOf("Sir", "Miss")) { _, which ->
                brain.setGender(if (which == 1) "female" else "male")
            }
            .show()
    }

    private fun ask(q: String) {
        if (brain.busy) return
        if (!brain.hasKey()) {
            promptKey { ask(q) }
            return
        }
        addMsg(q, true)
        val bubble = addMsg("...", false)
        brain.ask(q) { reply ->
            bubble.text = reply
            speak(reply)
        }
    }

    private fun listenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return flat.contains(packageName)
    }

    private fun askNotificationAccess() {
        if (listenerEnabled() || prefs.getBoolean("asked_notif", false)) return
        prefs.edit().putBoolean("asked_notif", true).apply()
        AlertDialog.Builder(this)
            .setTitle("Notification access")
            .setMessage("Jarvis needs notification access to read your notifications aloud when it opens.")
            .setPositiveButton("Open settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun readNotifications() {
        val t = brain.notificationSummary()
        if (t.isEmpty()) return
        addMsg(t, false)
        speak(t)
    }

    private val seen = HashMap<String, String>()

    override fun onResume() {
        super.onResume()
        NotifService.listener = { sbn -> ui.post { announce(sbn) } }
        brain.onCameraRequest = { q -> launchCamera(q) }
        if (alwaysOn) ui.postDelayed({ startAlways() }, 500)
    }

    override fun onPause() {
        NotifService.listener = null
        brain.onCameraRequest = null
        if (alwaysOn) stopAlways()
        super.onPause()
    }

    private fun announce(n: StatusBarNotification) {
        if (n.isOngoing || n.packageName == packageName) return
        if ((n.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY) != 0) return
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
        addMsg(line, false)
        speaker.speak(line, false)
        NotifService.instance?.markRead(n)
    }

    private fun pauseListening() {
        speaking = true
        recognizer?.cancel()
        listeningActive = false
    }

    private fun doneSpeaking() {
        speaking = false
        if (alwaysOn) ui.postDelayed({ startAlways() }, 500)
    }

    private fun setAlways(on: Boolean) {
        alwaysOn = on
        prefs.edit().putBoolean("always", on).apply()
        alwaysBtn.text = if (on) "Always listening: ON (say Jarvis)" else "Always listening: OFF"
        if (on) {
            if (prefs.getBoolean("bg", false)) setBackground(false)
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 3)
                return
            }
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            startAlways()
        } else {
            stopAlways()
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 4) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                setBackground(true)
            }
        }
        if (requestCode == 3) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED && alwaysOn) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                startAlways()
            } else {
                alwaysOn = false
                alwaysBtn.text = "Always listening: OFF"
            }
        }
    }

    private fun stopAlways() {
        recognizer?.cancel()
        recognizer?.destroy()
        recognizer = null
        listeningActive = false
        awaitingCommand = false
    }

    private fun restartSoon(ms: Long) {
        listeningActive = false
        ui.postDelayed({ startAlways() }, ms)
    }

    private fun startAlways() {
        if (!alwaysOn || speaking || brain.busy || listeningActive) return
        if (MeetingService.recording) { restartSoon(5000); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Speech recognition is not available on this phone.", Toast.LENGTH_LONG).show()
            return
        }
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
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                            alwaysOn = false
                            alwaysBtn.text = "Always listening: OFF"
                        }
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
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        listeningActive = true
        recognizer?.startListening(i)
    }

    private fun reply(t: String) {
        addMsg(t, false)
        speak(t)
    }

    private fun handleHeard(text: String) {
        val t = text.lowercase().trim()
        if (t.isEmpty()) return
        if (awaitingCommand) {
            awaitingCommand = false
            ask(text)
            return
        }
        val idx = t.indexOf("jarvis")
        if (idx < 0) return
        if (t.contains("daddy") && t.contains("home")) {
            val n = brain.notificationSummary()
            reply("Welcome home, " + brain.title() + ". All systems are online. " + n)
            return
        }
        val cmd = t.substring(idx + 6).trim()
        if (cmd.isEmpty()) {
            awaitingCommand = true
            reply("Yes, " + brain.title() + "?")
        } else {
            ask(cmd)
        }
    }

    private fun setBackground(on: Boolean) {
        if (!on) {
            stopService(Intent(this, ListenService::class.java))
            prefs.edit().putBoolean("bg", false).apply()
            bgBtn.text = "Background mode: OFF"
            return
        }
        if (alwaysOn) setAlways(false)
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED
        ) {
            need.add("android.permission.POST_NOTIFICATIONS")
        }
        if (need.isNotEmpty()) {
            requestPermissions(need.toTypedArray(), 4)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            AlertDialog.Builder(this)
                .setTitle("Display over other apps")
                .setMessage("Turn this on for Jarvis so it can open apps from the background. Then come back and tap Background mode again.")
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName)))
                }
                .setNegativeButton("Not now", null)
                .show()
            return
        }
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName) && !prefs.getBoolean("asked_battery", false)) {
            prefs.edit().putBoolean("asked_battery", true).apply()
            AlertDialog.Builder(this)
                .setTitle("Keep Jarvis running")
                .setMessage("Allow Jarvis to ignore battery optimisation so it keeps listening with the screen off. Then come back and tap Background mode again.")
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + packageName)))
                }
                .setNegativeButton("Not now", null)
                .show()
            return
        }
        startForegroundService(Intent(this, ListenService::class.java))
        prefs.edit().putBoolean("bg", true).apply()
        bgBtn.text = "Background mode: ON"
    }
}
