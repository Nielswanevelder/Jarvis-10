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

        window.statusBarColor = 0xFF060D16.toInt()
        window.navigationBarColor = 0xFF060D16.toInt()
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(0xFF060D16.toInt())
        root.setPadding(px(16), px(12), px(16), px(12))
        root.fitsSystemWindows = true

        val title = TextView(this)
        title.text = "J A R V I S"
        title.setTextColor(0xFF27C4FF.toInt())
        title.textSize = 22f
        title.gravity = Gravity.CENTER
        title.typeface = Typeface.create("sans-serif-light", Typeface.BOLD)
        title.setShadowLayer(18f, 0f, 0f, 0xAA27C4FF.toInt())
        title.setPadding(0, px(6), 0, px(10))
        root.addView(title, LinearLayout.LayoutParams(-1, -2))

        val line = View(this)
        line.background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0x0027C4FF, 0xFF27C4FF.toInt(), 0x0027C4FF))
        root.addView(line, LinearLayout.LayoutParams(-1, px(1)))

        scroll = ScrollView(this)
        scroll.isVerticalScrollBarEnabled = false
        logBox = LinearLayout(this)
        logBox.orientation = LinearLayout.VERTICAL
        logBox.setPadding(0, px(8), 0, px(8))
        scroll.addView(logBox, FrameLayout.LayoutParams(-1, -2))
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        fun half(): LinearLayout.LayoutParams {
            val lp = LinearLayout.LayoutParams(0, -1, 1f)
            lp.setMargins(px(4), px(4), px(4), px(4))
            return lp
        }
        fun pair(first: Button, second: Button) {
            val r = LinearLayout(this)
            r.orientation = LinearLayout.HORIZONTAL
            r.addView(first, half())
            r.addView(second, half())
            root.addView(r, LinearLayout.LayoutParams(-1, px(60)))
        }

        val mic = Button(this)
        mic.text = "\uD83C\uDF99  Tap to talk"
        mic.setOnClickListener { speaker.stop(); listen() }
        style(mic, 0xFF27C4FF.toInt(), 0xFF04121F.toInt(), 30)
        mic.textSize = 18f
        mic.typeface = Typeface.DEFAULT_BOLD
        val micLp = LinearLayout.LayoutParams(-1, px(60))
        micLp.setMargins(px(4), px(6), px(4), px(6))
        root.addView(mic, micLp)

        alwaysOn = prefs.getBoolean("always", false)
        alwaysBtn = Button(this)
        toggleStyle(alwaysBtn)
        alwaysBtn.text = if (alwaysOn) "Always listening: ON (say Jarvis)" else "Always listening: OFF"
        alwaysBtn.setOnClickListener { setAlways(!alwaysOn) }

        bgBtn = Button(this)
        toggleStyle(bgBtn)
        bgBtn.text = if (prefs.getBoolean("bg", false)) "Background mode: ON" else "Background mode: OFF"
        bgBtn.setOnClickListener { setBackground(!prefs.getBoolean("bg", false)) }
        pair(alwaysBtn, bgBtn)

        val chessBtn = Button(this)
        chessBtn.text = "\u265E  Chess"
        chessBtn.setOnClickListener { openChess() }
        style(chessBtn, 0xFF0F1D2C.toInt(), 0xFFDFF3FF.toInt(), 16)
        val tradeBtn = Button(this)
        tradeBtn.text = "Trading keys (practice)"
        tradeBtn.setOnClickListener { promptTradeKeys() }
        style(tradeBtn, 0xFF0F1D2C.toInt(), 0xFFDFF3FF.toInt(), 16)
        pair(chessBtn, tradeBtn)

        val autoBtn = Button(this)
        toggleStyle(autoBtn)
        fun autoLabel() = if (AutoReply.isEnabled(this)) "Auto-reply: ON" else "Auto-reply: OFF"
        autoBtn.text = autoLabel()
        autoBtn.setOnClickListener {
            val on = !AutoReply.isEnabled(this)
            AutoReply.setFromCommand(this, if (on) "on" else "off")
            autoBtn.text = autoLabel()
            val missing = AutoReply.missingSmsPermissions(this)
            if (on && missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 43)
            if (on && NotifService.instance == null) {
                Toast.makeText(this, "For WhatsApp, switch on Notification access for Jarvis.", Toast.LENGTH_LONG).show()
                startActivity(android.content.Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
            }
        }
        val autoLp = LinearLayout.LayoutParams(-1, px(48))
        autoLp.setMargins(px(4), px(4), px(4), px(4))
        root.addView(autoBtn, autoLp)

        val lineBtn = Button(this)
        lineBtn.text = "Jarvis phone line"
        lineBtn.setOnClickListener { Calls.setup(this) }
        style(lineBtn, 0xFF0F1D2C.toInt(), 0xFFDFF3FF.toInt(), 16)
        val lineLp = LinearLayout.LayoutParams(-1, px(48))
        lineLp.setMargins(px(4), px(4), px(4), px(4))
        root.addView(lineBtn, lineLp)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        input = EditText(this)
        input.hint = "Or type here"
        input.textSize = 16f
        input.setTextColor(Color.WHITE)
        input.setHintTextColor(0xFF6F8AA0.toInt())
        input.setSingleLine(true)
        input.imeOptions = EditorInfo.IME_ACTION_SEND
        input.setOnEditorActionListener { _, a, _ ->
            if (a == EditorInfo.IME_ACTION_SEND) { send(); true } else false
        }
        val box = GradientDrawable()
        box.cornerRadius = px(24).toFloat()
        box.setColor(0xFF0F1D2C.toInt())
        box.setStroke(px(1), 0xFF1F4A66.toInt())
        input.background = box
        input.setPadding(px(18), 0, px(18), 0)
        val inputLp = LinearLayout.LayoutParams(0, px(48), 1f)
        inputLp.setMargins(px(4), 0, px(4), 0)
        row.addView(input, inputLp)
        fun small(label: String, click: () -> Unit) {
            val b = Button(this)
            b.text = label
            b.setOnClickListener { click() }
            style(b, 0xFF0F1D2C.toInt(), 0xFF27C4FF.toInt(), 24)
            b.minWidth = 0
            b.minimumWidth = 0
            b.setPadding(px(14), 0, px(14), 0)
            val lp = LinearLayout.LayoutParams(-2, px(48))
            lp.setMargins(px(4), 0, px(4), 0)
            row.addView(b, lp)
        }
        small("Key") { promptKey(null) }
        small("Voice") { promptVoiceKey() }
        val rowLp = LinearLayout.LayoutParams(-1, -2)
        rowLp.setMargins(0, px(6), 0, 0)
        root.addView(row, rowLp)

        setContentView(root)
        firstRunSetup()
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

    /** Rounded, flat button with a touch ripple. */
    private fun style(b: Button, fill: Int, textColor: Int, radius: Int) {
        val shape = GradientDrawable()
        shape.cornerRadius = px(radius).toFloat()
        shape.setColor(fill)
        b.background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x5527C4FF), shape, null)
        b.setTextColor(textColor)
        b.isAllCaps = false
        b.textSize = 14f
        b.stateListAnimator = null
    }

    /** A button that lights up whenever its label says ON. */
    private fun toggleStyle(b: Button) {
        style(b, 0xFF0F1D2C.toInt(), 0xFF8FA9BF.toInt(), 16)
        b.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(t: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(t: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(t: android.text.Editable?) {
                val on = t?.contains(": ON") == true
                style(b, if (on) 0xFF12506E.toInt() else 0xFF0F1D2C.toInt(), if (on) Color.WHITE else 0xFF8FA9BF.toInt(), 16)
                b.textSize = 13f
            }
        })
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
        bg.setColor(if (me) 0xFF14506E.toInt() else 0xFF0F1D2C.toInt())
        if (!me) bg.setStroke(px(1), 0xFF1F4A66.toInt())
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
        Lang.listen(this, i)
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

    /** Short walkthrough for someone opening Jarvis for the first time. */
    private fun firstRunSetup() {
        if (!prefs.getString("key", "").isNullOrEmpty() || prefs.getBoolean("setup_done", false)) return
        AlertDialog.Builder(this)
            .setTitle("Hi, I'm Jarvis")
            .setMessage("Let's set me up.\n\n1. Tap Get a key, make a free Groq account and copy your API key.\n2. Come back, tap Enter key and paste it.\n3. Allow the permissions you want me to use.\n4. Tap the microphone and say: hi Jarvis.")
            .setCancelable(true)
            .setNeutralButton("Get a key") { _, _ ->
                startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://console.groq.com/keys")))
            }
            .setPositiveButton("Enter key") { _, _ -> prefs.edit().putBoolean("setup_done", true).apply(); promptKey(null) }
            .setNegativeButton("Later", null)
            .show()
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

    // follow-up window: for a few seconds after a reply, no need to say "Jarvis" again
    private var followUp = false
    private var followUntil = 0L

    private fun ask(q: String) {
        followUp = true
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
        if (followUp) {
            followUp = false
            followUntil = System.currentTimeMillis() + 9000L
        }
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
        Lang.listen(this, i)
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
        if (idx < 0) {
            if (System.currentTimeMillis() < followUntil) {
                followUntil = 0L
                if (t !in listOf("stop", "thank you", "thanks", "never mind", "okay")) ask(text)
            }
            return
        }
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
