package com.niel.jarvis

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.telephony.SmsManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

class Brain(private val ctx: Context, private val say: (String) -> Unit) {

    private val ui = Handler(Looper.getMainLooper())
    private val prefs = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
    private val history = JSONArray()
    private var model: String? = null

    @Volatile
    var busy = false

    @Volatile
    private var toolsRan = false

    var onCameraRequest: ((String) -> Unit)? = null
    var onHistoryCleared: (() -> Unit)? = null
    var onSing: ((List<String>) -> Unit)? = null
    var onSpeakIn: ((String, String) -> Unit)? = null

    @Volatile
    private var pendingForeign: Pair<String, String>? = null

    @Volatile
    private var batteryWarned = false

    private val eventsAnnounced = HashSet<String>()

    @Volatile
    private var pendingSong: List<String>? = null

    private class PendingOrder(val symbol: String, val qty: Int, val side: String, val turn: Int, val at: Long)

    @Volatile
    private var pendingOrder: PendingOrder? = null

    @Volatile
    private var turnCount = 0

    @Volatile
    private var lastUserText = ""

    init {
        val saved = try { JSONArray(prefs.getString("history", "[]")) } catch (e: Exception) { JSONArray() }
        for (i in 0 until saved.length()) history.put(saved.get(i))
        val a = remindersArray()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            scheduleReminder(o.getLong("id"), o.getLong("due"), o.getString("text"))
        }
    }

    private val persona = "You are Jarvis, a polite British butler style assistant. Reply in one to three short sentences, except when reading briefings, news or notes aloud. Use your tools whenever they fit. When the user says good morning, give the morning briefing. When asked to sing, write short original lyrics of at most 12 lines, or use a public domain song, and call sing_song with the full lyrics. Never write out the lyrics of a copyrighted song: offer to play the real song or to write an original song in a similar style instead. For trading you only carry out the user's explicit instructions in the practice account. Never suggest what to buy or sell and never give investment advice. Always call prepare_order first, read it back, and only call confirm_order when the user says confirm in a later message. When asked to translate something, call say_in_language with the translated text and keep your own reply to a few words. For general knowledge questions use search_wikipedia."

    fun hasKey(): Boolean = (prefs.getString("key", "") ?: "").isNotEmpty()

    fun resetModel() {
        model = null
    }

    fun ask(q: String, done: (String) -> Unit) {
        if (busy) return
        val key = prefs.getString("key", "") ?: ""
        if (key.isEmpty()) {
            done("Please open the Jarvis app and enter your Groq key first.")
            return
        }
        busy = true
        turnCount++
        lastUserText = q
        history.put(JSONObject().put("role", "user").put("content", q))
        thread {
            toolsRan = false
            pendingSong = null
            pendingForeign = null
            val reply = try {
                runChat(key)
            } catch (e: Exception) {
                if (history.length() > 0) history.remove(history.length() - 1)
                val msg = e.message ?: ""
                val netProblem = e is java.io.IOException || msg.startsWith("429") || msg.startsWith("5")
                if (netProblem && !toolsRan) {
                    try { offline(q) } catch (e2: Exception) { "Sorry, that failed: ${e2.message}" }
                } else {
                    "Sorry, that failed: $msg"
                }
            }
            busy = false
            val song = pendingSong
            pendingSong = null
            val foreign = pendingForeign
            pendingForeign = null
            ui.post {
                done(reply)
                if (song != null) onSing?.invoke(song)
                if (foreign != null) onSpeakIn?.invoke(foreign.first, foreign.second)
            }
        }
    }

    private fun http(url: String, key: String, body: String?): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = if (body == null) "GET" else "POST"
        c.setRequestProperty("Authorization", "Bearer $key")
        c.setRequestProperty("Content-Type", "application/json")
        c.connectTimeout = 10000
        c.readTimeout = 60000
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) throw Exception("$code ${text.take(150)}")
        return text
    }

    private fun pickModel(key: String): String {
        val data = JSONObject(http("https://api.groq.com/openai/v1/models", key, null)).getJSONArray("data")
        val ids = ArrayList<String>()
        for (i in 0 until data.length()) ids.add(data.getJSONObject(i).getString("id"))
        for (p in listOf("openai/gpt-oss-120b", "openai/gpt-oss-20b", "llama-3.3-70b-versatile", "llama-3.1-8b-instant")) {
            if (ids.contains(p)) return p
        }
        val bad = Regex("whisper|guard|tts|orpheus|playai|compound|embed|safeguard|distil", RegexOption.IGNORE_CASE)
        return ids.firstOrNull { !bad.containsMatchIn(it) } ?: throw Exception("no chat models available")
    }

    private fun tool(name: String, desc: String, vararg params: String): JSONObject {
        val props = JSONObject()
        val req = JSONArray()
        for (raw in params) {
            val p = raw.removeSuffix("?")
            val numeric = p == "seconds" || p == "hour" || p == "minute" || p == "minutes" || p == "amount" || p == "quantity" || p == "value" || p == "days"
            props.put(p, JSONObject().put("type", if (numeric) "number" else "string"))
            if (!raw.endsWith("?")) req.put(p)
        }
        val fn = JSONObject()
            .put("name", name)
            .put("description", desc)
            .put("parameters", JSONObject().put("type", "object").put("properties", props).put("required", req))
        return JSONObject().put("type", "function").put("function", fn)
    }

    private fun toolDefs(): JSONArray {
        val a = JSONArray()
        a.put(tool("get_time", "Get the current local date and time."))
        a.put(tool("set_timer", "Start a countdown timer. The app announces when it ends.", "seconds"))
        a.put(tool("open_app", "Open an installed app on this phone by its name, for example Spotify.", "app"))
        a.put(tool("call_contact", "Call a person from the phone contacts by name, or a phone number.", "name"))
        a.put(tool("send_text", "Send an SMS text message to a contact by name, or a phone number.", "name", "message"))
        a.put(tool("get_weather", "Get the current temperature and weather where the user is."))
        a.put(tool("get_location", "Get the town or city where the user currently is."))
        a.put(tool("read_notifications", "Read out the notifications currently on the phone."))
        a.put(tool("whatsapp_message", "Open a WhatsApp chat with a contact and prepare a message. The user taps send.", "name", "message"))
        a.put(tool("set_alarm", "Set an alarm at a time of day using 24 hour clock values.", "hour", "minute"))
        a.put(tool("navigate", "Start navigation to a place or address in Google Maps.", "destination"))
        a.put(tool("save_note", "Save a short note for the user to read back later.", "text"))
        a.put(tool("read_notes", "Read out all the saved notes."))
        a.put(tool("clear_notes", "Delete all saved notes."))
        a.put(tool("get_calendar", "Read the user's calendar events for today and tomorrow."))
        a.put(tool("add_event", "Add a calendar event. Day is today or tomorrow. Hour and minute use a 24 hour clock.", "title", "hour", "minute", "day"))
        a.put(tool("get_news", "Read the top news headlines."))
        a.put(tool("morning_briefing", "Give a morning briefing with the weather, calendar and notifications."))
        a.put(tool("reply_to_message", "Reply to the last message notification that Jarvis read out.", "message"))
        a.put(tool("set_reminder", "Remind the user after a number of minutes. Jarvis speaks the reminder aloud when it is due.", "minutes", "text"))
        a.put(tool("list_add", "Add an item to a list. The list is shopping or todo.", "list", "item"))
        a.put(tool("list_read", "Read out a list. The list is shopping or todo.", "list"))
        a.put(tool("list_remove", "Remove or tick off an item from a list.", "list", "item"))
        a.put(tool("list_clear", "Empty a whole list.", "list"))
        a.put(tool("remember_fact", "Remember a lasting fact about the user, such as a preference or a name.", "fact"))
        a.put(tool("forget_fact", "Forget a remembered fact about the user.", "fact"))
        a.put(tool("look", "Take a photo with the phone camera and describe what is in it. Use when the user asks what they are looking at.", "question?"))
        a.put(tool("currency_rate", "Convert an amount between two currencies using three letter codes like USD and EUR.", "from", "to", "amount?"))
        a.put(tool("stock_price", "Get the latest share price for a stock ticker symbol like AAPL.", "symbol"))
        a.put(tool("sports_result", "Get the latest match result for a sports team.", "team"))
        a.put(tool("routine", "Run a routine. Names: leaving, bedtime, arriving.", "name"))
        a.put(tool("play_music", "Search for music in Spotify or YouTube. Service is spotify or youtube.", "query", "service?"))
        a.put(tool("get_exact_location", "Get the user's exact current location: street address, coordinates and accuracy. Use when asked for the exact location or the address."))
        a.put(tool("sing_song", "Sing a song aloud. Pass the complete lyrics, one line per line break. Only original lyrics or public domain songs.", "lyrics"))
        a.put(tool("trading_account", "Show the practice trading account: cash, buying power and total value."))
        a.put(tool("trading_positions", "List the open positions in the practice trading account."))
        a.put(tool("prepare_order", "Prepare a market order in the practice trading account. Side is buy or sell and quantity is a whole number of shares. This does not place it.", "symbol", "quantity", "side"))
        a.put(tool("confirm_order", "Place the prepared order. Only call this after the user has said confirm in a new message."))
        a.put(tool("cancel_order", "Cancel the prepared order without placing it."))
        a.put(tool("share_location", "Send the user's current location as a Google Maps link to a contact by text message or WhatsApp.", "name", "via?"))
        a.put(tool("save_parking", "Remember where the user parked the car, using the current location."))
        a.put(tool("find_parking", "Start walking directions back to the saved parking spot."))
        a.put(tool("search_wikipedia", "Look something up on Wikipedia and give a short summary.", "query"))
        a.put(tool("say_in_language", "Say a translated phrase aloud in another language. Pass the translated text and the language name.", "text", "language"))
        a.put(tool("add_expense", "Log money the user spent.", "amount", "category?", "note?"))
        a.put(tool("expense_summary", "Total of the logged spending. Period is today, week, month or all.", "period?"))
        a.put(tool("journal_add", "Add an entry to the user's journal.", "text"))
        a.put(tool("journal_read", "Read recent journal entries.", "days?"))
        a.put(tool("habit_log", "Log that the user did a habit today, for example working out.", "habit"))
        a.put(tool("habit_check", "Count how often the user did a habit recently.", "habit", "days?"))
        a.put(tool("set_personality", "Change Jarvis's personality, for example sarcastic, calm, cheerful or butler.", "mode"))
        a.put(tool("calculate", "Calculate a maths expression exactly, for example 12 * (3 + 4) or 15 percent of 80.", "expression"))
        a.put(tool("convert_units", "Convert between units such as km and miles, kg and pounds, celsius and fahrenheit, litres and gallons.", "value", "from", "to"))
        a.put(tool("birthdays", "List upcoming birthdays from the contacts.", "days?"))
        a.put(tool("recent_calls", "Read the recent call log. Which is missed or all.", "which?"))
        a.put(tool("set_drive_mode", "Turn drive mode on or off. In drive mode notifications are read aloud in Background mode.", "mode"))
        a.put(tool("set_proactive", "Turn proactive alerts on or off. These are low battery and upcoming event alerts in Background mode.", "mode"))
        a.put(tool("set_morning_briefing", "Set the time of the automatic daily morning briefing in Background mode. Use hour -1 to turn it off.", "hour", "minute"))
        a.put(tool("decline_call", "Decline or hang up the phone call that is ringing right now."))
        a.put(tool("set_title", "Set how to address the user. The title is sir or miss.", "title"))
        a.put(tool("forget_conversation", "Forget the saved conversation history and clear the chat."))
        a.put(tool("set_email", "Save the user's email address for emailing notes to themselves.", "address"))
        a.put(tool("email_me", "Open an email to the user with their notes, lists, facts or conversation so they are saved in Gmail. What is notes, lists, conversation or everything.", "what?"))
        return a
    }

    private fun runChat(key: String): String {
        if (model == null) model = pickModel(key)
        val msgs = JSONArray(history.toString())
        for (round in 0 until 5) {
            val all = JSONArray()
            all.put(JSONObject().put("role", "system").put("content", persona + " Today is " + java.text.SimpleDateFormat("EEEE d MMMM yyyy HH:mm", Locale.ENGLISH).format(java.util.Date()) + "." + factsText() + " Address the user as " + title() + " now and then." + personalityText()))
            for (k in 0 until msgs.length()) all.put(msgs.get(k))
            val body = JSONObject()
                .put("model", model)
                .put("max_tokens", 500)
                .put("tools", toolDefs())
                .put("messages", all)
            val resp = http("https://api.groq.com/openai/v1/chat/completions", key, body.toString())
            val m = JSONObject(resp).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            val content = if (m.isNull("content")) "" else m.getString("content").trim()
            val calls = m.optJSONArray("tool_calls")
            if (calls == null || calls.length() == 0) {
                val out = if (content.isEmpty()) "Apologies, I have nothing to say." else content
                history.put(JSONObject().put("role", "assistant").put("content", out))
                saveHistory()
                return out
            }
            msgs.put(JSONObject().put("role", "assistant").put("content", content).put("tool_calls", calls))
            for (c in 0 until calls.length()) {
                val call = calls.getJSONObject(c)
                val fn = call.getJSONObject("function")
                val args = try { JSONObject(fn.optString("arguments", "{}")) } catch (e: Exception) { JSONObject() }
                toolsRan = true
                val result = try { runTool(fn.getString("name"), args) } catch (e: Exception) { "Error: ${e.message}" }
                msgs.put(
                    JSONObject().put("role", "tool")
                        .put("tool_call_id", call.getString("id"))
                        .put("content", result)
                )
            }
        }
        return "Sorry, I got stuck on that one."
    }

    private fun runTool(name: String, args: JSONObject): String {
        return when (name) {
            "get_time" -> java.text.DateFormat.getDateTimeInstance().format(java.util.Date())
            "set_timer" -> {
                val s = args.optDouble("seconds", 0.0).toLong().coerceIn(1L, 86400L)
                ui.postDelayed({ say("Timer done.") }, s * 1000)
                "Timer set for $s seconds."
            }
            "open_app" -> openApp(args.optString("app", ""))
            "call_contact" -> callContact(args.optString("name", ""))
            "send_text" -> sendText(args.optString("name", ""), args.optString("message", ""))
            "get_weather" -> weather()
            "get_location" -> locationText()
            "read_notifications" -> notificationSummary().ifEmpty { "Notification access is off. Turn it on in settings." }
            "whatsapp_message" -> whatsappMessage(args.optString("name", ""), args.optString("message", ""))
            "set_alarm" -> alarm(args.optDouble("hour", 7.0).toInt(), args.optDouble("minute", 0.0).toInt())
            "navigate" -> navigate(args.optString("destination", ""))
            "save_note" -> saveNote(args.optString("text", ""))
            "read_notes" -> readNotes()
            "clear_notes" -> clearNotes()
            "get_calendar" -> calendarSummary()
            "add_event" -> addEvent(
                args.optString("title", "Event"),
                args.optDouble("hour", 9.0).toInt(),
                args.optDouble("minute", 0.0).toInt(),
                args.optString("day", "today")
            )
            "get_news" -> news()
            "morning_briefing" -> briefing()
            "reply_to_message" -> replyToMessage(args.optString("message", ""))
            "set_reminder" -> setReminder(args.optDouble("minutes", 1.0), args.optString("text", ""))
            "list_add" -> listAdd(args.optString("list", ""), args.optString("item", ""))
            "list_read" -> listRead(args.optString("list", ""))
            "list_remove" -> listRemove(args.optString("list", ""), args.optString("item", ""))
            "list_clear" -> listClear(args.optString("list", ""))
            "remember_fact" -> rememberFact(args.optString("fact", ""))
            "forget_fact" -> forgetFact(args.optString("fact", ""))
            "look" -> look(args.optString("question", ""))
            "currency_rate" -> currency(args.optString("from", "USD"), args.optString("to", "EUR"), args.optDouble("amount", 1.0))
            "stock_price" -> stock(args.optString("symbol", ""))
            "sports_result" -> lastResult(args.optString("team", ""))
            "routine" -> routine(args.optString("name", ""))
            "play_music" -> playMusic(args.optString("query", ""), args.optString("service", ""))
            "get_exact_location" -> exactLocationText()
            "sing_song" -> singSong(args.optString("lyrics", ""))
            "trading_account" -> tradingAccount()
            "trading_positions" -> tradingPositions()
            "prepare_order" -> prepareOrder(args.optString("symbol", ""), args.optDouble("quantity", 0.0).toInt(), args.optString("side", ""))
            "confirm_order" -> confirmOrder()
            "cancel_order" -> cancelOrder()
            "share_location" -> shareLocation(args.optString("name", ""), args.optString("via", ""))
            "save_parking" -> saveParking()
            "find_parking" -> findParking()
            "search_wikipedia" -> wiki(args.optString("query", ""))
            "say_in_language" -> sayInLanguage(args.optString("text", ""), args.optString("language", ""))
            "add_expense" -> addExpense(args.optDouble("amount", 0.0), args.optString("category", ""), args.optString("note", ""))
            "expense_summary" -> expenseSummary(args.optString("period", "all"))
            "journal_add" -> journalAdd(args.optString("text", ""))
            "journal_read" -> journalRead(args.optDouble("days", 7.0).toInt())
            "habit_log" -> habitLog(args.optString("habit", ""))
            "habit_check" -> habitCheck(args.optString("habit", ""), args.optDouble("days", 7.0).toInt())
            "set_personality" -> setPersonality(args.optString("mode", ""))
            "calculate" -> calculate(args.optString("expression", ""))
            "convert_units" -> convertUnits(args.optDouble("value", 0.0), args.optString("from", ""), args.optString("to", ""))
            "birthdays" -> birthdaysTool(args.optDouble("days", 7.0).toInt())
            "recent_calls" -> recentCalls(args.optString("which", "all"))
            "set_drive_mode" -> setDrive(args.optString("mode", ""))
            "set_proactive" -> setProactive(args.optString("mode", ""))
            "set_morning_briefing" -> setBriefingTime(args.optDouble("hour", -1.0).toInt(), args.optDouble("minute", 0.0).toInt())
            "decline_call" -> declineCall()
            "set_title" -> setTitle(args.optString("title", "sir"))
            "forget_conversation" -> clearConversation()
            "set_email" -> setEmail(args.optString("address", ""))
            "email_me" -> emailMe(args.optString("what", "everything"))
            else -> "Unknown tool."
        }
    }

    private fun norm(s: String) = s.lowercase().replace(Regex("[^a-z0-9]"), "")

    private fun openApp(name: String): String {
        val q = norm(name)
        if (q.isEmpty()) return "Which app?"
        val pm = ctx.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(main, 0)
        val match = apps.firstOrNull { norm(it.loadLabel(pm).toString()) == q }
            ?: apps.firstOrNull { norm(it.loadLabel(pm).toString()).contains(q) }
            ?: return "I could not find an app called $name."
        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
            ?: return "I cannot open that app."
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(launch)
        return "Opening ${match.loadLabel(pm)}."
    }

    private fun findNumber(name: String): String? {
        if (Regex("^[+0-9 ()-]{5,}$").matches(name.trim())) return name.replace(" ", "")
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val c = ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
            arrayOf("%$name%"),
            null
        )
        c?.use { if (it.moveToFirst()) return it.getString(1) }
        return null
    }

    private fun callContact(name: String): String {
        if (ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED)
            return "I need phone permission. Please allow it in settings and ask again."
        val num = findNumber(name) ?: return "I could not find a number for $name. Check contacts permission."
        val i = Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(num)))
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        return "Calling $name."
    }

    private fun sendText(name: String, message: String): String {
        if (message.isBlank()) return "What should the message say?"
        if (ctx.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED)
            return "I need SMS permission. Please allow it in settings and ask again."
        val num = findNumber(name) ?: return "I could not find a number for $name. Check contacts permission."
        @Suppress("DEPRECATION")
        val sms = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else SmsManager.getDefault()
        sms.sendMultipartTextMessage(num, null, sms.divideMessage(message), null, null)
        return "Text sent to $name."
    }

    private fun waNumber(raw: String): String {
        val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager
        var iso = tm.networkCountryIso.uppercase()
        if (iso.isEmpty()) iso = Locale.getDefault().country
        val e164 = android.telephony.PhoneNumberUtils.formatNumberToE164(raw, iso)
        return (e164 ?: raw).filter { it.isDigit() }
    }

    private fun whatsappMessage(name: String, message: String): String {
        if (message.isBlank()) return "What should the message say?"
        val raw = findNumber(name) ?: return "I could not find a number for $name. Check contacts permission."
        val url = "https://wa.me/" + waNumber(raw) + "?text=" + Uri.encode(message)
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        i.setPackage("com.whatsapp")
        try {
            ctx.startActivity(i)
        } catch (e: Exception) {
            i.setPackage(null)
            ctx.startActivity(i)
        }
        return "WhatsApp is ready for $name. Tap send."
    }

    private fun currentLocation(): Location? {
        val coarse = ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val fine = ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!coarse && !fine) return null
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var best: Location? = null
        for (p in lm.getProviders(true)) {
            val l = try { lm.getLastKnownLocation(p) } catch (e: SecurityException) { null }
            if (l != null && (best == null || l.time > best.time)) best = l
        }
        return best
    }

    private fun placeName(loc: Location): String {
        return try {
            if (!Geocoder.isPresent()) return "your area"
            @Suppress("DEPRECATION")
            val list = Geocoder(ctx, Locale.getDefault()).getFromLocation(loc.latitude, loc.longitude, 1)
            val a = list?.firstOrNull()
            a?.locality ?: a?.subAdminArea ?: a?.adminArea ?: "your area"
        } catch (e: Exception) {
            "your area"
        }
    }

    private fun locationText(): String {
        val loc = currentLocation()
            ?: return "I cannot get your location. Allow location permission, and open Maps once so the phone has a fix."
        return "You are in " + placeName(loc) + "."
    }

    private fun weather(): String {
        val loc = currentLocation()
            ?: return "I cannot get your location. Allow location permission, and open Maps once so the phone has a fix."
        val url = "https://api.open-meteo.com/v1/forecast?latitude=" + loc.latitude +
            "&longitude=" + loc.longitude + "&current=temperature_2m,weather_code&timezone=auto"
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 15000
        val txt = c.inputStream.bufferedReader().use { it.readText() }
        val cur = JSONObject(txt).getJSONObject("current")
        val t = Math.round(cur.getDouble("temperature_2m"))
        val code = cur.optInt("weather_code", 0)
        val sky = when {
            code == 0 -> "clear"
            code in 1..3 -> "partly cloudy"
            code == 45 || code == 48 -> "foggy"
            code in 51..67 -> "rainy"
            code in 71..77 -> "snowy"
            code in 80..82 -> "showery"
            code >= 95 -> "stormy"
            else -> "mixed"
        }
        return "It is $t degrees Celsius and $sky in " + placeName(loc) + "."
    }

    fun notificationSummary(): String {
        val svc = NotifService.instance ?: return ""
        val list = svc.activeNotifications.filter { !it.isOngoing && it.packageName != ctx.packageName }
        if (list.isEmpty()) return "You have no new notifications."
        val pm = ctx.packageManager
        val sb = StringBuilder("You have ${list.size} notifications. ")
        for (n in list.take(8)) {
            val ex = n.notification.extras
            val app = try {
                pm.getApplicationLabel(pm.getApplicationInfo(n.packageName, 0)).toString()
            } catch (e: Exception) {
                n.packageName
            }
            val title = ex.getCharSequence("android.title")?.toString() ?: ""
            val text = (ex.getCharSequence("android.text")?.toString() ?: "").take(100)
            sb.append("$app. $title. $text. ")
            svc.markRead(n)
        }
        return sb.toString()
    }

    private fun alarm(hour: Int, minute: Int): String {
        val i = Intent(android.provider.AlarmClock.ACTION_SET_ALARM)
        i.putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour)
        i.putExtra(android.provider.AlarmClock.EXTRA_MINUTES, minute)
        i.putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, "Jarvis")
        i.putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        return "Alarm set for " + hour + ":" + minute.toString().padStart(2, '0') + "."
    }

    private fun navigate(dest: String): String {
        if (dest.isBlank()) return "Where to?"
        val i = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + Uri.encode(dest)))
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        i.setPackage("com.google.android.apps.maps")
        try {
            ctx.startActivity(i)
        } catch (e: Exception) {
            val j = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(dest)))
            j.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(j)
        }
        return "Navigating to $dest."
    }

    private fun notes(): JSONArray {
        return try { JSONArray(prefs.getString("notes", "[]")) } catch (e: Exception) { JSONArray() }
    }

    private fun saveNote(t: String): String {
        if (t.isBlank()) return "What should I note?"
        val a = notes()
        a.put(t)
        prefs.edit().putString("notes", a.toString()).apply()
        return "Noted."
    }

    private fun readNotes(): String {
        val a = notes()
        if (a.length() == 0) return "You have no notes."
        val sb = StringBuilder("Your notes. ")
        for (i in 0 until a.length()) sb.append("${i + 1}. ${a.getString(i)}. ")
        return sb.toString()
    }

    private fun clearNotes(): String {
        prefs.edit().remove("notes").apply()
        return "Notes cleared."
    }

    private fun calendarSummary(): String {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED)
            return "I need calendar permission."
        val start = System.currentTimeMillis()
        val cal = java.util.Calendar.getInstance()
        cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
        cal.set(java.util.Calendar.HOUR_OF_DAY, 23)
        cal.set(java.util.Calendar.MINUTE, 59)
        val end = cal.timeInMillis
        val uri = android.provider.CalendarContract.Instances.CONTENT_URI.buildUpon()
        android.content.ContentUris.appendId(uri, start)
        android.content.ContentUris.appendId(uri, end)
        val c = ctx.contentResolver.query(
            uri.build(),
            arrayOf(
                android.provider.CalendarContract.Instances.TITLE,
                android.provider.CalendarContract.Instances.BEGIN,
                android.provider.CalendarContract.Instances.ALL_DAY
            ),
            null,
            null,
            android.provider.CalendarContract.Instances.BEGIN + " ASC"
        )
        val sb = StringBuilder()
        val fmt = java.text.SimpleDateFormat("EEEE HH:mm", Locale.getDefault())
        var count = 0
        c?.use {
            while (it.moveToNext() && count < 8) {
                val title = it.getString(0) ?: "Event"
                val begin = it.getLong(1)
                val allDay = it.getInt(2) == 1
                sb.append(title)
                if (allDay) sb.append(" all day. ") else sb.append(" on " + fmt.format(java.util.Date(begin)) + ". ")
                count++
            }
        }
        return if (count == 0) "You have nothing on your calendar until tomorrow night." else "Your calendar. $sb"
    }

    private fun addEvent(title: String, hour: Int, minute: Int, day: String): String {
        val cal = java.util.Calendar.getInstance()
        if (day.lowercase().contains("tomorrow")) cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
        cal.set(java.util.Calendar.HOUR_OF_DAY, hour)
        cal.set(java.util.Calendar.MINUTE, minute)
        cal.set(java.util.Calendar.SECOND, 0)
        val i = Intent(Intent.ACTION_INSERT)
        i.data = android.provider.CalendarContract.Events.CONTENT_URI
        i.putExtra(android.provider.CalendarContract.Events.TITLE, title)
        i.putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, cal.timeInMillis)
        i.putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, cal.timeInMillis + 3600000L)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
        return "I have opened the event. Tap save to confirm."
    }

    private fun news(): String {
        val c = URL("https://feeds.bbci.co.uk/news/rss.xml").openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 15000
        val xml = c.inputStream.bufferedReader().use { it.readText() }
        val re = Regex("<item>.*?<title>(?:<!\\[CDATA\\[)?(.*?)(?:\\]\\]>)?</title>", RegexOption.DOT_MATCHES_ALL)
        val titles = re.findAll(xml).map { it.groupValues[1].trim() }.take(5).toList()
        if (titles.isEmpty()) return "I could not get the news."
        return "Top headlines. " + titles.joinToString(". ") + "."
    }

    private fun briefing(): String {
        val sb = StringBuilder("Good morning, " + title() + ". ")
        sb.append(try { weather() } catch (e: Exception) { "" }).append(" ")
        sb.append(calendarSummary()).append(" ")
        val bd = birthdayText(0)
        if (bd.isNotEmpty()) sb.append(bd).append(" ")
        sb.append(notificationSummary())
        return sb.toString()
    }

    private fun replyToMessage(msg: String): String {
        if (msg.isBlank()) return "What should the reply say?"
        val svc = NotifService.instance
        val last = NotifService.lastReplyable
        if (svc == null || last == null) return "I have no message to reply to."
        return if (svc.replyTo(last, msg)) "Reply sent." else "I could not reply to that one."
    }

    private fun remindersArray(): JSONArray {
        return try { JSONArray(prefs.getString("reminders", "[]")) } catch (e: Exception) { JSONArray() }
    }

    private fun scheduleReminder(id: Long, due: Long, text: String) {
        val delay = (due - System.currentTimeMillis()).coerceAtLeast(1000L)
        ui.postDelayed({ fireReminder(id, text) }, delay)
    }

    private fun fireReminder(id: Long, text: String) {
        val a = remindersArray()
        val keep = JSONArray()
        var found = false
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.getLong("id") == id) found = true else keep.put(o)
        }
        if (!found) return
        prefs.edit().putString("reminders", keep.toString()).apply()
        say("Reminder, " + title() + ". $text")
    }

    private fun setReminder(minutes: Double, text: String): String {
        if (text.isBlank()) return "What should I remind you about?"
        val m = minutes.coerceIn(0.1, 10080.0)
        val due = System.currentTimeMillis() + (m * 60000.0).toLong()
        val id = System.nanoTime()
        val a = remindersArray()
        a.put(JSONObject().put("id", id).put("due", due).put("text", text))
        prefs.edit().putString("reminders", a.toString()).apply()
        scheduleReminder(id, due, text)
        return "I will remind you in " + Math.round(m) + " minutes."
    }

    private fun listsObj(): JSONObject {
        return try { JSONObject(prefs.getString("lists", "{}")) } catch (e: Exception) { JSONObject() }
    }

    private fun listKey(n: String): String {
        val k = n.lowercase().trim()
        return when {
            k.contains("shop") || k.contains("groc") -> "shopping"
            k.isEmpty() || k.contains("do") -> "to-do"
            else -> k
        }
    }

    private fun listAdd(list: String, item: String): String {
        if (item.isBlank()) return "What should I add?"
        val key = listKey(list)
        val o = listsObj()
        val a = o.optJSONArray(key) ?: JSONArray()
        a.put(item)
        o.put(key, a)
        prefs.edit().putString("lists", o.toString()).apply()
        return "Added $item to your $key list."
    }

    private fun listRead(list: String): String {
        val key = listKey(list)
        val a = listsObj().optJSONArray(key)
        if (a == null || a.length() == 0) return "Your $key list is empty."
        val sb = StringBuilder("Your $key list. ")
        for (i in 0 until a.length()) sb.append(a.getString(i)).append(". ")
        return sb.toString()
    }

    private fun listRemove(list: String, item: String): String {
        val key = listKey(list)
        val o = listsObj()
        val a = o.optJSONArray(key) ?: return "Your $key list is empty."
        val keep = JSONArray()
        var removed = false
        for (i in 0 until a.length()) {
            val s = a.getString(i)
            if (!removed && s.lowercase().contains(item.lowercase().trim())) removed = true else keep.put(s)
        }
        o.put(key, keep)
        prefs.edit().putString("lists", o.toString()).apply()
        return if (removed) "Removed $item from your $key list." else "I could not find $item on your $key list."
    }

    private fun listClear(list: String): String {
        val key = listKey(list)
        val o = listsObj()
        o.remove(key)
        prefs.edit().putString("lists", o.toString()).apply()
        return "Your $key list is cleared."
    }

    private fun factsArray(): JSONArray {
        return try { JSONArray(prefs.getString("facts", "[]")) } catch (e: Exception) { JSONArray() }
    }

    private fun factsText(): String {
        val a = factsArray()
        if (a.length() == 0) return ""
        val sb = StringBuilder(" Things you know about the user: ")
        for (i in 0 until a.length()) sb.append(a.getString(i)).append(". ")
        return sb.toString()
    }

    private fun rememberFact(f: String): String {
        if (f.isBlank()) return "What should I remember?"
        val a = factsArray()
        a.put(f)
        prefs.edit().putString("facts", a.toString()).apply()
        return "I will remember that."
    }

    private fun forgetFact(f: String): String {
        val a = factsArray()
        val keep = JSONArray()
        var removed = false
        for (i in 0 until a.length()) {
            val s = a.getString(i)
            if (s.lowercase().contains(f.lowercase().trim())) removed = true else keep.put(s)
        }
        prefs.edit().putString("facts", keep.toString()).apply()
        return if (removed) "Forgotten." else "I did not have that noted."
    }

    private fun getText(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 15000
        c.setRequestProperty("User-Agent", "Jarvis/1.0")
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun currency(from: String, to: String, amount: Double): String {
        val f = from.trim().uppercase()
        val t = to.trim().uppercase()
        val j = JSONObject(getText("https://api.frankfurter.app/latest?amount=" + amount + "&from=" + f + "&to=" + t))
        val r = j.getJSONObject("rates").getDouble(t)
        return "$amount $f is " + String.format(Locale.US, "%.2f", r) + " $t."
    }

    private fun stock(sym: String): String {
        if (sym.isBlank()) return "Which stock?"
        var s = sym.trim().lowercase()
        val us = !s.contains(".")
        if (us) s += ".us"
        val csv = getText("https://stooq.com/q/l/?s=" + s + "&f=sd2t2ohlcv&h&e=csv")
        val lines = csv.trim().lines()
        if (lines.size < 2) return "I could not find that stock."
        val cols = lines[1].split(",")
        if (cols.size < 7 || cols[6] == "N/D") return "I could not find a price for $sym."
        return sym.uppercase() + " last traded at " + cols[6] + (if (us) " dollars" else "") + " on " + cols[1] + "."
    }

    private fun lastResult(team: String): String {
        if (team.isBlank()) return "Which team?"
        val t = JSONObject(getText("https://www.thesportsdb.com/api/v1/json/3/searchteams.php?t=" + Uri.encode(team)))
        val teams = t.optJSONArray("teams") ?: return "I could not find a team called $team."
        val first = teams.getJSONObject(0)
        val id = first.optString("idTeam", "")
        val name = first.optString("strTeam", team)
        val e = JSONObject(getText("https://www.thesportsdb.com/api/v1/json/3/eventslast.php?id=" + id))
        val res = e.optJSONArray("results") ?: return "I could not find a recent result for $name."
        var best: JSONObject? = null
        for (i in 0 until res.length()) {
            val ev = res.getJSONObject(i)
            if (best == null || ev.optString("dateEvent", "") > best.optString("dateEvent", "")) best = ev
        }
        if (best == null) return "I could not find a recent result for $name."
        val hs = best.optString("intHomeScore", "")
        val aws = best.optString("intAwayScore", "")
        val home = best.optString("strHomeTeam", "")
        val away = best.optString("strAwayTeam", "")
        val date = best.optString("dateEvent", "")
        if (hs.isEmpty() || hs == "null") return "$home against $away on $date has no score yet."
        return "$home $hs, $away $aws, on $date."
    }

    private fun routine(name: String): String {
        val n = name.lowercase()
        return when {
            n.contains("leav") || n.contains("out") ->
                "Right away, " + title() + ". " + (try { weather() } catch (e: Exception) { "" }) + " " +
                    calendarSummary() + " Do not forget your keys, wallet and phone."
            n.contains("night") || n.contains("bed") -> {
                val pending = remindersArray().length()
                "Good night, " + title() + ". " + calendarSummary() + (if (pending > 0) " You have $pending reminders pending." else "")
            }
            n.contains("home") || n.contains("arriv") -> "Welcome home, " + title() + ". " + notificationSummary()
            else -> "I do not know a routine called $name."
        }
    }

    private fun playMusic(query: String, service: String): String {
        if (query.isBlank()) return "What should I play?"
        val yt = service.lowercase().contains("youtube")
        val uri = if (yt) "https://www.youtube.com/results?search_query=" + Uri.encode(query) else "spotify:search:" + Uri.encode(query)
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (yt) i.setPackage("com.google.android.youtube")
        try {
            ctx.startActivity(i)
        } catch (e: Exception) {
            i.setPackage(null)
            try {
                ctx.startActivity(i)
            } catch (e2: Exception) {
                return "I could not open " + (if (yt) "YouTube" else "Spotify") + "."
            }
        }
        return "Searching " + (if (yt) "YouTube" else "Spotify") + " for $query."
    }

    private fun look(q: String): String {
        val cb = onCameraRequest ?: return "I can only use the camera while the Jarvis app is open on screen."
        ui.post { cb(q) }
        return "Opening the camera. Take the photo and I will describe it."
    }

    fun describePhoto(bytes: ByteArray, question: String, done: (String) -> Unit) {
        val key = prefs.getString("key", "") ?: ""
        if (key.isEmpty()) {
            done("Please enter your Groq key first.")
            return
        }
        thread {
            val out = try {
                vision(key, bytes, question)
            } catch (e: Exception) {
                "Sorry, I could not look at that: ${e.message}"
            }
            ui.post { done(out) }
        }
    }

    private fun vision(key: String, raw: ByteArray, question: String): String {
        val data = JSONObject(http("https://api.groq.com/openai/v1/models", key, null)).getJSONArray("data")
        val ids = ArrayList<String>()
        for (i in 0 until data.length()) ids.add(data.getJSONObject(i).getString("id"))
        val vm = ids.firstOrNull { it.contains("scout") }
            ?: ids.firstOrNull { it.contains("llama-4") }
            ?: ids.firstOrNull { it.contains("vision") }
            ?: throw Exception("no vision model on your Groq account")
        val bounds = BitmapFactory.Options()
        bounds.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 1280 || bounds.outHeight / sample > 1280) sample *= 2
        val opts = BitmapFactory.Options()
        opts.inSampleSize = sample
        val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size, opts) ?: throw Exception("could not read the photo")
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, bos)
        val b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
        val ask = if (question.isBlank()) "Describe what you see." else question
        val content = JSONArray()
            .put(JSONObject().put("type", "text").put("text", ask + " Answer in one or two short sentences."))
            .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/jpeg;base64," + b64)))
        val body = JSONObject()
            .put("model", vm)
            .put("max_tokens", 300)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
        val resp = http("https://api.groq.com/openai/v1/chat/completions", key, body.toString())
        val m = JSONObject(resp).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        return if (m.isNull("content")) "I could not tell." else m.getString("content").trim()
    }

    private fun numberOf(w: String): Int? {
        val words = mapOf(
            "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6,
            "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12,
            "fifteen" to 15, "twenty" to 20, "thirty" to 30, "forty" to 40, "sixty" to 60
        )
        val x = w.trim()
        return x.toIntOrNull() ?: words[x]
    }

    private fun minutesOf(n: Int, unit: String): Double {
        return when {
            unit.startsWith("sec") -> n / 60.0
            unit.startsWith("hour") -> n * 60.0
            else -> n.toDouble()
        }
    }

    private fun offline(q: String): String {
        var t = q.lowercase().trim().replace("a.m.", "am").replace("p.m.", "pm").trimEnd('.', '!', '?')
        for (p in listOf("hey jarvis ", "jarvis ", "please ", "can you ", "could you ")) {
            if (t.startsWith(p)) t = t.removePrefix(p)
        }
        fun args(vararg kv: Pair<String, Any>): JSONObject {
            val o = JSONObject()
            for ((k, v) in kv) o.put(k, v)
            return o
        }

        if (t.contains("what time") || t == "time") {
            return "It is " + java.text.SimpleDateFormat("HH:mm", Locale.getDefault()).format(java.util.Date()) + "."
        }
        if (t.contains("what day") || t.contains("today's date") || t.contains("date today") || t.contains("what is the date")) {
            return "Today is " + java.text.SimpleDateFormat("EEEE d MMMM", Locale.ENGLISH).format(java.util.Date()) + "."
        }

        Regex("^(?:open|launch|start)\\s+(.+)$").matchEntire(t)?.let {
            return runTool("open_app", args("app" to it.groupValues[1]))
        }
        Regex("^(?:send\\s+(?:a\\s+)?(?:text|message|sms)\\s+to|text|sms)\\s+(.+?)\\s+(?:saying|that says|say)\\s+(.+)$").matchEntire(t)?.let {
            return runTool("send_text", args("name" to it.groupValues[1], "message" to it.groupValues[2]))
        }
        Regex("^(?:send\\s+a\\s+)?whatsapp\\s+(?:to\\s+)?(.+?)\\s+(?:saying|that says|say)\\s+(.+)$").matchEntire(t)?.let {
            return runTool("whatsapp_message", args("name" to it.groupValues[1], "message" to it.groupValues[2]))
        }
        Regex("^(?:call|ring|phone)\\s+(.+)$").matchEntire(t)?.let {
            return runTool("call_contact", args("name" to it.groupValues[1]))
        }
        Regex("^(?:set\\s+)?(?:a\\s+)?timer\\s+(?:for\\s+)?([a-z0-9]+)\\s*(seconds?|minutes?|hours?)$").matchEntire(t)?.let {
            val n = numberOf(it.groupValues[1]) ?: return "I did not catch the time for the timer."
            return runTool("set_timer", args("seconds" to (minutesOf(n, it.groupValues[2]) * 60.0)))
        }
        Regex("^remind me in ([a-z0-9]+)\\s*(seconds?|minutes?|hours?)\\s+to\\s+(.+)$").matchEntire(t)?.let {
            val n = numberOf(it.groupValues[1]) ?: return "I did not catch the time for the reminder."
            return runTool("set_reminder", args("minutes" to minutesOf(n, it.groupValues[2]), "text" to it.groupValues[3]))
        }
        Regex("^(?:set\\s+)?(?:an\\s+)?(?:alarm\\s+(?:for|at)|wake me(?:\\s+up)?\\s+at)\\s+(\\d{1,2})(?:[: ](\\d{2}))?\\s*(am|pm)?$").matchEntire(t)?.let {
            var h = it.groupValues[1].toInt()
            val min = if (it.groupValues[2].isEmpty()) 0 else it.groupValues[2].toInt()
            val ap = it.groupValues[3]
            if (ap == "pm" && h < 12) h += 12
            if (ap == "am" && h == 12) h = 0
            return runTool("set_alarm", args("hour" to h, "minute" to min))
        }
        Regex("^add\\s+(.+?)\\s+to\\s+(?:my\\s+|the\\s+)?(.+?)\\s+list$").matchEntire(t)?.let {
            return runTool("list_add", args("list" to it.groupValues[2], "item" to it.groupValues[1]))
        }
        Regex("^(?:read|what(?:'s| is) on)\\s+(?:my\\s+|the\\s+)?(.+?)\\s+list$").matchEntire(t)?.let {
            return runTool("list_read", args("list" to it.groupValues[1]))
        }
        if (t.contains("my notes")) return runTool("read_notes", JSONObject())
        Regex("^(?:note(?: that)?|remember(?: that)?)\\s+(.+)$").matchEntire(t)?.let {
            return runTool("save_note", args("text" to it.groupValues[1]))
        }
        Regex("^(?:navigate to|take me to|directions to|navigate)\\s+(.+)$").matchEntire(t)?.let {
            return runTool("navigate", args("destination" to it.groupValues[1]))
        }
        Regex("^play\\s+(.+?)(?:\\s+on\\s+(spotify|youtube))?$").matchEntire(t)?.let {
            return runTool("play_music", args("query" to it.groupValues[1], "service" to it.groupValues[2]))
        }
        if (t.contains("notification")) return notificationSummary()
        if (t.contains("calendar") || t.contains("schedule")) return calendarSummary()
        if (t.contains("exact") || t.contains("my address")) return exactLocationText()
        if (t.contains("where am i")) return locationText()

        if (t.contains("decline") || t.contains("reject") || t == "hang up") return declineCall()
        Regex("^call me (sir|miss|ma'am)$").matchEntire(t)?.let {
            return setTitle(it.groupValues[1])
        }
        if (t.contains("forget the conversation") || t.contains("forget our conversation") || t.contains("clear the conversation")) {
            return clearConversation()
        }

        return "I cannot reach the internet, so I can only do simple things like opening apps, calling, texting, timers, alarms, reminders, lists and notes."
    }

    fun title(): String {
        return if ((prefs.getString("gender", "") ?: "") == "female") "miss" else "sir"
    }

    fun hasGender(): Boolean = (prefs.getString("gender", "") ?: "").isNotEmpty()

    fun setGender(g: String) {
        prefs.edit().putString("gender", g).apply()
    }

    private fun setTitle(t: String): String {
        val x = t.lowercase()
        val female = x.contains("miss") || x.contains("ma'am") || x.contains("madam") || x.contains("female") || x.contains("lady")
        setGender(if (female) "female" else "male")
        return "Very good. I will call you " + title() + "."
    }

    private fun saveHistory() {
        while (history.length() > 20 || (history.length() > 0 && history.getJSONObject(0).optString("role") != "user")) {
            history.remove(0)
        }
        prefs.edit().putString("history", history.toString()).apply()
    }

    fun savedMessages(): List<Pair<Boolean, String>> {
        val out = ArrayList<Pair<Boolean, String>>()
        for (i in 0 until history.length()) {
            val o = history.getJSONObject(i)
            out.add(Pair(o.optString("role") == "user", o.optString("content")))
        }
        return out
    }

    private fun clearConversation(): String {
        while (history.length() > 0) history.remove(history.length() - 1)
        prefs.edit().remove("history").apply()
        ui.post { onHistoryCleared?.invoke() }
        return "Conversation forgotten."
    }

    private fun declineCall(): String {
        if (ctx.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED)
            return "I need permission to manage calls. Please allow it in settings."
        val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as android.telecom.TelecomManager
        return try {
            @Suppress("DEPRECATION")
            if (tm.endCall()) "Call declined." else "There is no call to decline."
        } catch (e: SecurityException) {
            "I am not allowed to end calls."
        }
    }

    private fun setEmail(a: String): String {
        val x = a.trim().replace(" ", "")
        if (!x.contains("@")) return "That does not look like an email address."
        prefs.edit().putString("email", x).apply()
        return "I have saved your email address."
    }

    private fun emailMe(what: String): String {
        val w = what.lowercase()
        val all = w.isBlank() || w.contains("all") || w.contains("everything")
        val sb = StringBuilder()
        if (all || w.contains("note")) {
            val n = notes()
            sb.append("NOTES\n")
            for (i in 0 until n.length()) sb.append("- ").append(n.getString(i)).append("\n")
            sb.append("\n")
        }
        if (all || w.contains("list")) {
            val o = listsObj()
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                sb.append(k.uppercase()).append(" LIST\n")
                val a = o.optJSONArray(k) ?: JSONArray()
                for (i in 0 until a.length()) sb.append("- ").append(a.getString(i)).append("\n")
                sb.append("\n")
            }
        }
        if (all) {
            val f = factsArray()
            sb.append("FACTS\n")
            for (i in 0 until f.length()) sb.append("- ").append(f.getString(i)).append("\n")
            sb.append("\n")
        }
        if (all || w.contains("conv") || w.contains("chat")) {
            sb.append("CONVERSATION\n")
            for (m in savedMessages()) sb.append(if (m.first) "You: " else "Jarvis: ").append(m.second).append("\n")
        }
        val to = prefs.getString("email", "") ?: ""
        val i = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + to))
        i.putExtra(Intent.EXTRA_SUBJECT, "Jarvis backup")
        i.putExtra(Intent.EXTRA_TEXT, sb.toString())
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(i)
        } catch (e: Exception) {
            return "I could not open an email app."
        }
        return if (to.isEmpty()) "The email is ready. Add your address and tap send." else "The email to you is ready. Tap send."
    }

    private fun singSong(lyrics: String): String {
        val lines = lyrics.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.take(16)
        if (lines.isEmpty()) return "What should I sing?"
        pendingSong = lines
        return "I will sing it right after this."
    }

    private fun freshLocation(): Location? {
        val coarse = ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val fine = ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!coarse && !fine) return null
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (Build.VERSION.SDK_INT >= 30) {
            val provider = when {
                fine && lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
                else -> null
            }
            if (provider != null) {
                val latch = java.util.concurrent.CountDownLatch(1)
                var got: Location? = null
                try {
                    lm.getCurrentLocation(provider, null, ctx.mainExecutor) { loc ->
                        got = loc
                        latch.countDown()
                    }
                    latch.await(15, java.util.concurrent.TimeUnit.SECONDS)
                } catch (e: SecurityException) {
                }
                if (got != null) return got
            }
        }
        return currentLocation()
    }

    private fun exactLocationText(): String {
        val loc = freshLocation()
            ?: return "I cannot get your location. Allow location permission and make sure location is switched on."
        val acc = Math.round(loc.accuracy)
        val coords = String.format(Locale.US, "%.5f, %.5f", loc.latitude, loc.longitude)
        var addr = ""
        try {
            if (Geocoder.isPresent()) {
                @Suppress("DEPRECATION")
                val list = Geocoder(ctx, Locale.getDefault()).getFromLocation(loc.latitude, loc.longitude, 1)
                val a = list?.firstOrNull()
                if (a != null && a.maxAddressLineIndex >= 0) addr = a.getAddressLine(0) ?: ""
            }
        } catch (e: Exception) {
        }
        val head = if (addr.isEmpty()) "I could not look up the street address." else "You are at $addr."
        return "$head The accuracy is about $acc meters. Coordinates: $coords."
    }

    private fun alpaca(method: String, path: String, body: String?): String {
        val id = prefs.getString("alpaca_id", "") ?: ""
        val secret = prefs.getString("alpaca_secret", "") ?: ""
        if (id.isEmpty() || secret.isEmpty()) {
            throw Exception("Trading keys are not set. Tap the Trading button in the app and add your Alpaca paper keys.")
        }
        val c = URL("https://paper-api.alpaca.markets" + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.setRequestProperty("APCA-API-KEY-ID", id)
        c.setRequestProperty("APCA-API-SECRET-KEY", secret)
        c.setRequestProperty("Content-Type", "application/json")
        c.connectTimeout = 15000
        c.readTimeout = 15000
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        val stream = if (code in 200..299) c.inputStream else c.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) throw Exception("The broker said $code: " + text.take(150))
        return text
    }

    private fun money(v: String): String {
        val d = v.toDoubleOrNull() ?: return v
        return String.format(Locale.US, "%.2f", d)
    }

    private fun tradingAccount(): String {
        val j = JSONObject(alpaca("GET", "/v2/account", null))
        return "Practice account. Cash " + money(j.optString("cash")) + " dollars, buying power " +
            money(j.optString("buying_power")) + ", total value " + money(j.optString("equity")) + "."
    }

    private fun tradingPositions(): String {
        val a = JSONArray(alpaca("GET", "/v2/positions", null))
        if (a.length() == 0) return "You have no open positions in the practice account."
        val sb = StringBuilder("Your practice positions. ")
        for (i in 0 until minOf(a.length(), 6)) {
            val p = a.getJSONObject(i)
            sb.append(p.optString("symbol")).append(", ").append(p.optString("qty")).append(" shares, profit or loss ")
                .append(money(p.optString("unrealized_pl"))).append(" dollars. ")
        }
        return sb.toString()
    }

    private fun prepareOrder(symbol: String, qty: Int, side: String): String {
        val sym = symbol.trim().uppercase()
        val sd = side.trim().lowercase()
        if (!Regex("^[A-Z.]{1,6}$").matches(sym)) return "I did not catch a valid stock symbol."
        if (sd != "buy" && sd != "sell") return "Do you want to buy or sell?"
        if (qty < 1 || qty > 100) return "I only handle 1 to 100 whole shares per order."
        pendingOrder = PendingOrder(sym, qty, sd, turnCount, System.currentTimeMillis())
        return "Ready, in your practice account: $sd $qty shares of $sym at the market price. Tell the user to say confirm to place it, or cancel."
    }

    private fun cancelOrder(): String {
        pendingOrder = null
        return "The order is cancelled."
    }

    private fun confirmOrder(): String {
        val p = pendingOrder ?: return "There is no order waiting to be confirmed."
        if (p.turn >= turnCount) return "The user must say confirm in a new message first."
        if (System.currentTimeMillis() - p.at > 120000L) {
            pendingOrder = null
            return "That order expired. Please ask again."
        }
        val said = lastUserText.lowercase()
        if (Regex("\\b(don't|do not|cancel|stop|never mind|no)\\b").containsMatchIn(said)) {
            pendingOrder = null
            return "Understood, I have not placed the order."
        }
        if (!Regex("\\b(confirm|confirmed|yes|go ahead|do it|place it|execute)\\b").containsMatchIn(said)) {
            return "The user has not said confirm yet."
        }
        pendingOrder = null
        val body = JSONObject()
            .put("symbol", p.symbol)
            .put("qty", p.qty.toString())
            .put("side", p.side)
            .put("type", "market")
            .put("time_in_force", "day")
        val j = JSONObject(alpaca("POST", "/v2/orders", body.toString()))
        return "Order placed in your practice account: " + p.side + " " + p.qty + " shares of " + p.symbol +
            ". Status: " + j.optString("status", "sent") + "."
    }

    private fun shareLocation(name: String, via: String): String {
        val loc = freshLocation()
            ?: return "I cannot get your location. Allow location permission and make sure location is switched on."
        val link = "https://maps.google.com/?q=" + String.format(Locale.US, "%.6f,%.6f", loc.latitude, loc.longitude)
        val text = "My location: $link"
        return if (via.lowercase().contains("whatsapp")) whatsappMessage(name, text) else sendText(name, text)
    }

    private fun saveParking(): String {
        val loc = freshLocation()
            ?: return "I cannot get your location. Allow location permission and make sure location is switched on."
        prefs.edit().putString("parking", String.format(Locale.US, "%.6f,%.6f", loc.latitude, loc.longitude)).apply()
        return "I have saved where you parked."
    }

    private fun findParking(): String {
        val p = prefs.getString("parking", "") ?: ""
        if (p.isEmpty()) return "You have not saved a parking spot."
        val i = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$p&mode=w"))
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        i.setPackage("com.google.android.apps.maps")
        try {
            ctx.startActivity(i)
        } catch (e: Exception) {
            val j = Intent(Intent.ACTION_VIEW, Uri.parse("geo:$p?q=$p"))
            j.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(j)
        }
        return "Walking directions to your car."
    }

    private fun wiki(q: String): String {
        if (q.isBlank()) return "What should I look up?"
        val s = JSONArray(getText("https://en.wikipedia.org/w/api.php?action=opensearch&limit=1&format=json&search=" + Uri.encode(q)))
        val titles = s.optJSONArray(1)
        val title = titles?.optString(0, "") ?: ""
        if (title.isEmpty()) return "I found nothing on Wikipedia for $q."
        val j = JSONObject(getText("https://en.wikipedia.org/api/rest_v1/page/summary/" + Uri.encode(title.replace(" ", "_"))))
        var ex = j.optString("extract", "")
        if (ex.length > 450) {
            val cut = ex.lastIndexOf(". ", 450)
            ex = if (cut > 100) ex.substring(0, cut + 1) else ex.substring(0, 450)
        }
        return if (ex.isEmpty()) "I found $title but no summary." else "$title. $ex"
    }

    private fun langTag(l: String): String {
        val x = l.lowercase().trim()
        val map = mapOf(
            "spanish" to "es", "french" to "fr", "german" to "de", "dutch" to "nl", "italian" to "it",
            "portuguese" to "pt", "polish" to "pl", "turkish" to "tr", "arabic" to "ar", "russian" to "ru",
            "japanese" to "ja", "chinese" to "zh", "korean" to "ko", "hindi" to "hi", "swedish" to "sv",
            "norwegian" to "nb", "danish" to "da", "greek" to "el", "afrikaans" to "af"
        )
        return map[x] ?: (if (x.length in 2..3) x else "en")
    }

    private fun sayInLanguage(text: String, lang: String): String {
        if (text.isBlank()) return "What should I say?"
        pendingForeign = Pair(text.trim(), langTag(lang))
        return "I will say it in $lang right after this."
    }

    private fun expensesArray(): JSONArray {
        return try { JSONArray(prefs.getString("expenses", "[]")) } catch (e: Exception) { JSONArray() }
    }

    private fun currencyCode(): String {
        return try { java.util.Currency.getInstance(Locale.getDefault()).currencyCode } catch (e: Exception) { "" }
    }

    private fun addExpense(amount: Double, category: String, note: String): String {
        if (amount <= 0.0) return "How much was it?"
        val cat = if (category.isBlank()) "general" else category.lowercase().trim()
        val a = expensesArray()
        a.put(JSONObject().put("t", System.currentTimeMillis()).put("amount", amount).put("cat", cat).put("note", note))
        prefs.edit().putString("expenses", a.toString()).apply()
        return "Logged " + String.format(Locale.US, "%.2f", amount) + " " + currencyCode() + " for " + cat + "."
    }

    private fun expenseSummary(period: String): String {
        val p = period.lowercase()
        val cal = java.util.Calendar.getInstance()
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        var label = "in total"
        var since = 0L
        if (p.contains("today")) {
            since = cal.timeInMillis
            label = "today"
        } else if (p.contains("week")) {
            cal.add(java.util.Calendar.DAY_OF_YEAR, -6)
            since = cal.timeInMillis
            label = "over the last 7 days"
        } else if (p.contains("month")) {
            cal.set(java.util.Calendar.DAY_OF_MONTH, 1)
            since = cal.timeInMillis
            label = "this month"
        }
        val a = expensesArray()
        var total = 0.0
        val cats = LinkedHashMap<String, Double>()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optLong("t", 0L) < since) continue
            val amt = o.optDouble("amount", 0.0)
            total += amt
            val c = o.optString("cat", "general")
            cats[c] = (cats[c] ?: 0.0) + amt
        }
        if (total <= 0.0) return "You have not logged any spending $label."
        val sb = StringBuilder("You spent " + String.format(Locale.US, "%.2f", total) + " " + currencyCode() + " " + label + ". ")
        val top = cats.entries.sortedByDescending { it.value }.take(3)
        for (e in top) sb.append(e.key).append(" ").append(String.format(Locale.US, "%.2f", e.value)).append(". ")
        return sb.toString()
    }

    private fun journalAdd(text: String): String {
        if (text.isBlank()) return "What should I write?"
        val a = try { JSONArray(prefs.getString("journal", "[]")) } catch (e: Exception) { JSONArray() }
        a.put(JSONObject().put("t", System.currentTimeMillis()).put("text", text))
        prefs.edit().putString("journal", a.toString()).apply()
        return "Added to your journal."
    }

    private fun journalRead(days: Int): String {
        val a = try { JSONArray(prefs.getString("journal", "[]")) } catch (e: Exception) { JSONArray() }
        val since = System.currentTimeMillis() - days.coerceIn(1, 365) * 86400000L
        val fmt = java.text.SimpleDateFormat("EEEE", Locale.ENGLISH)
        val sb = StringBuilder()
        var n = 0
        for (i in a.length() - 1 downTo 0) {
            val o = a.getJSONObject(i)
            if (o.optLong("t", 0L) < since || n >= 8) continue
            sb.append(fmt.format(java.util.Date(o.optLong("t", 0L)))).append(": ").append(o.optString("text")).append(". ")
            n++
        }
        return if (n == 0) "There are no journal entries in that time." else "Your journal. $sb"
    }

    private fun habitsObj(): JSONObject {
        return try { JSONObject(prefs.getString("habits", "{}")) } catch (e: Exception) { JSONObject() }
    }

    private fun habitLog(h: String): String {
        val key = h.lowercase().trim()
        if (key.isEmpty()) return "Which habit?"
        val o = habitsObj()
        val a = o.optJSONArray(key) ?: JSONArray()
        a.put(System.currentTimeMillis())
        o.put(key, a)
        prefs.edit().putString("habits", o.toString()).apply()
        return "Logged $key."
    }

    private fun habitCheck(h: String, days: Int): String {
        val key = h.lowercase().trim()
        val a = habitsObj().optJSONArray(key)
        val d = days.coerceIn(1, 365)
        if (a == null) return "You have not logged $key yet."
        val since = System.currentTimeMillis() - d * 86400000L
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val dayset = HashSet<String>()
        var count = 0
        for (i in 0 until a.length()) {
            val t = a.getLong(i)
            if (t >= since) {
                count++
                dayset.add(fmt.format(java.util.Date(t)))
            }
        }
        return "You did $key $count times on ${dayset.size} different days in the last $d days."
    }

    private fun setPersonality(mode: String): String {
        val m = mode.trim().lowercase()
        if (m.isEmpty() || m == "butler" || m == "normal" || m == "default") {
            prefs.edit().remove("personality").apply()
            return "Back to the classic butler."
        }
        prefs.edit().putString("personality", m).apply()
        return "Very well. I shall be $m."
    }

    private fun personalityText(): String {
        val m = prefs.getString("personality", "") ?: ""
        return if (m.isEmpty()) "" else " Your personality is $m. Keep it fun but still helpful."
    }

    private class ExprParser(val s: String) {
        var i = 0

        fun parse(): Double {
            val v = expr()
            skip()
            if (i < s.length) throw Exception("I could not read that expression")
            return v
        }

        private fun skip() {
            while (i < s.length && s[i] == ' ') i++
        }

        private fun expr(): Double {
            var v = term()
            while (true) {
                skip()
                if (i < s.length && s[i] == '+') { i++; v += term() }
                else if (i < s.length && s[i] == '-') { i++; v -= term() }
                else break
            }
            return v
        }

        private fun term(): Double {
            var v = power()
            while (true) {
                skip()
                if (i < s.length && s[i] == '*') { i++; v *= power() }
                else if (i < s.length && s[i] == '/') { i++; v /= power() }
                else break
            }
            return v
        }

        private fun power(): Double {
            val base = unary()
            skip()
            if (i < s.length && s[i] == '^') {
                i++
                return Math.pow(base, power())
            }
            return base
        }

        private fun unary(): Double {
            skip()
            if (i < s.length && s[i] == '-') { i++; return -unary() }
            if (i < s.length && s[i] == '+') { i++; return unary() }
            return atom()
        }

        private fun atom(): Double {
            skip()
            if (i < s.length && s[i] == '(') {
                i++
                val v = expr()
                skip()
                if (i >= s.length || s[i] != ')') throw Exception("missing bracket")
                i++
                return v
            }
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
            if (start == i) throw Exception("I could not read that expression")
            return s.substring(start, i).toDouble()
        }
    }

    private fun calculate(expression: String): String {
        var e = expression.lowercase()
        e = Regex("(\\d+(?:\\.\\d+)?)\\s*(?:%|percent)\\s*of\\s*(\\d+(?:\\.\\d+)?)").replace(e) { "(" + it.groupValues[1] + "/100*" + it.groupValues[2] + ")" }
        e = e.replace("multiplied by", "*").replace("times", "*").replace("divided by", "/").replace(" over ", "/")
            .replace("to the power of", "^").replace("plus", "+").replace("minus", "-").replace("x", "*").replace(",", "")
        val v = ExprParser(e).parse()
        val shown = if (v == Math.floor(v) && Math.abs(v) < 1e12) v.toLong().toString() else String.format(Locale.US, "%.6f", v).trimEnd('0').trimEnd('.')
        return "The answer is $shown."
    }

    private fun convertUnits(v: Double, from: String, to: String): String {
        val canon = mapOf(
            "km" to "km", "kilometer" to "km", "kilometers" to "km", "kilometre" to "km", "kilometres" to "km",
            "m" to "m", "meter" to "m", "meters" to "m", "metre" to "m", "metres" to "m",
            "cm" to "cm", "centimeter" to "cm", "centimeters" to "cm", "mm" to "mm",
            "mi" to "mi", "mile" to "mi", "miles" to "mi", "ft" to "ft", "foot" to "ft", "feet" to "ft",
            "in" to "in", "inch" to "in", "inches" to "in", "yd" to "yd", "yard" to "yd", "yards" to "yd",
            "kg" to "kg", "kilo" to "kg", "kilos" to "kg", "kilogram" to "kg", "kilograms" to "kg",
            "g" to "g", "gram" to "g", "grams" to "g", "lb" to "lb", "lbs" to "lb", "pound" to "lb", "pounds" to "lb",
            "oz" to "oz", "ounce" to "oz", "ounces" to "oz",
            "l" to "l", "liter" to "l", "liters" to "l", "litre" to "l", "litres" to "l", "ml" to "ml",
            "gal" to "gal", "gallon" to "gal", "gallons" to "gal", "cup" to "cup", "cups" to "cup",
            "kmh" to "kmh", "kph" to "kmh", "mph" to "mph",
            "c" to "c", "celsius" to "c", "f" to "f", "fahrenheit" to "f", "k" to "k", "kelvin" to "k"
        )
        val factor = mapOf(
            "km" to 1000.0, "m" to 1.0, "cm" to 0.01, "mm" to 0.001, "mi" to 1609.344, "ft" to 0.3048, "in" to 0.0254, "yd" to 0.9144,
            "kg" to 1.0, "g" to 0.001, "lb" to 0.45359237, "oz" to 0.028349523,
            "l" to 1.0, "ml" to 0.001, "gal" to 3.785411784, "cup" to 0.2365882365,
            "kmh" to 0.2777778, "mph" to 0.44704
        )
        val group = mapOf(
            "km" to 1, "m" to 1, "cm" to 1, "mm" to 1, "mi" to 1, "ft" to 1, "in" to 1, "yd" to 1,
            "kg" to 2, "g" to 2, "lb" to 2, "oz" to 2,
            "l" to 3, "ml" to 3, "gal" to 3, "cup" to 3,
            "kmh" to 4, "mph" to 4, "c" to 5, "f" to 5, "k" to 5
        )
        val a = canon[from.lowercase().trim().replace(".", "").replace(" per hour", "")] ?: return "I do not know the unit $from."
        val b = canon[to.lowercase().trim().replace(".", "").replace(" per hour", "")] ?: return "I do not know the unit $to."
        if (group[a] != group[b]) return "I cannot convert $from to $to."
        val out: Double
        if (group[a] == 5) {
            val celsius = when (a) { "f" -> (v - 32.0) * 5.0 / 9.0; "k" -> v - 273.15; else -> v }
            out = when (b) { "f" -> celsius * 9.0 / 5.0 + 32.0; "k" -> celsius + 273.15; else -> celsius }
        } else {
            out = v * (factor[a] ?: 1.0) / (factor[b] ?: 1.0)
        }
        return String.format(Locale.US, "%.2f", v) + " $from is " + String.format(Locale.US, "%.2f", out) + " $to."
    }

    private fun birthdayList(daysAhead: Int): List<String> {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return emptyList()
        val out = ArrayList<String>()
        val fmt = java.text.SimpleDateFormat("MM-dd", Locale.US)
        val wanted = HashMap<String, Int>()
        for (d in 0..daysAhead) {
            val cal = java.util.Calendar.getInstance()
            cal.add(java.util.Calendar.DAY_OF_YEAR, d)
            wanted[fmt.format(cal.time)] = d
        }
        val c = ctx.contentResolver.query(
            ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.Data.DISPLAY_NAME, ContactsContract.CommonDataKinds.Event.START_DATE),
            ContactsContract.Data.MIMETYPE + "=? AND " + ContactsContract.CommonDataKinds.Event.TYPE + "=?",
            arrayOf(
                ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY.toString()
            ),
            null
        )
        c?.use {
            while (it.moveToNext()) {
                val name = it.getString(0) ?: continue
                val date = it.getString(1) ?: continue
                if (date.length < 5) continue
                val d = wanted[date.takeLast(5)] ?: continue
                out.add(name + (if (d == 0) " today" else if (d == 1) " tomorrow" else " in $d days"))
            }
        }
        return out
    }

    private fun birthdayText(daysAhead: Int): String {
        val l = birthdayList(daysAhead)
        return if (l.isEmpty()) "" else "Birthdays: " + l.joinToString(", ") + "."
    }

    private fun birthdaysTool(days: Int): String {
        val d = days.coerceIn(0, 60)
        val t = birthdayText(d)
        return if (t.isEmpty()) "I found no birthdays in the next $d days." else t
    }

    private fun recentCalls(which: String): String {
        if (ctx.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED)
            return "I need call log permission. Please allow it in settings."
        val q = android.os.Bundle()
        q.putStringArray(android.content.ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(android.provider.CallLog.Calls.DATE))
        q.putInt(android.content.ContentResolver.QUERY_ARG_SORT_DIRECTION, android.content.ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
        q.putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, 20)
        val c = ctx.contentResolver.query(
            android.provider.CallLog.Calls.CONTENT_URI,
            arrayOf(
                android.provider.CallLog.Calls.NUMBER,
                android.provider.CallLog.Calls.CACHED_NAME,
                android.provider.CallLog.Calls.TYPE,
                android.provider.CallLog.Calls.DATE
            ),
            q,
            null
        )
        val missedOnly = which.lowercase().contains("miss")
        val fmt = java.text.SimpleDateFormat("EEEE HH:mm", Locale.ENGLISH)
        val sb = StringBuilder()
        var n = 0
        c?.use {
            while (it.moveToNext() && n < 6) {
                val type = it.getInt(2)
                if (missedOnly && type != android.provider.CallLog.Calls.MISSED_TYPE) continue
                val who = it.getString(1) ?: it.getString(0) ?: "an unknown number"
                val kind = when (type) {
                    android.provider.CallLog.Calls.MISSED_TYPE -> "missed call from"
                    android.provider.CallLog.Calls.OUTGOING_TYPE -> "call to"
                    else -> "call from"
                }
                sb.append(kind).append(" ").append(who).append(" on ").append(fmt.format(java.util.Date(it.getLong(3)))).append(". ")
                n++
            }
        }
        return if (n == 0) (if (missedOnly) "You have no missed calls." else "Your call log is empty.") else "Your recent calls. $sb"
    }

    private fun wantsOn(mode: String): Boolean {
        val m = mode.lowercase()
        return m.contains("on") || m.contains("start") || m.contains("enable") || m.contains("yes")
    }

    private fun setDrive(mode: String): String {
        val on = wantsOn(mode)
        prefs.edit().putBoolean("drive", on).apply()
        return if (on) "Drive mode is on. In Background mode I will read your notifications aloud, and you can reply by voice."
        else "Drive mode is off."
    }

    private fun setProactive(mode: String): String {
        val on = wantsOn(mode)
        prefs.edit().putBoolean("proactive", on).apply()
        return if (on) "Proactive alerts are on." else "Proactive alerts are off."
    }

    private fun setBriefingTime(h: Int, m: Int): String {
        if (h < 0) {
            prefs.edit().remove("briefing_time").apply()
            return "Your automatic morning briefing is off."
        }
        val t = String.format(Locale.US, "%02d:%02d", h.coerceIn(0, 23), m.coerceIn(0, 59))
        prefs.edit().putString("briefing_time", t).apply()
        return "I will give your morning briefing at $t every day while Background mode is on."
    }

    fun proactiveCheck(): String {
        if (!prefs.getBoolean("proactive", true)) return ""
        val out = StringBuilder()
        val now = java.util.Calendar.getInstance()

        val bt = prefs.getString("briefing_time", "") ?: ""
        if (bt.length == 5) {
            val today = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now.time)
            val nowMin = now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE)
            val btMin = (bt.substring(0, 2).toIntOrNull() ?: 0) * 60 + (bt.substring(3, 5).toIntOrNull() ?: 0)
            val diff = nowMin - btMin
            if (diff in 0..15 && (prefs.getString("briefing_done", "") ?: "") != today) {
                prefs.edit().putString("briefing_done", today).apply()
                out.append(try { briefing() } catch (e: Exception) { "Good morning." }).append(" ")
            }
        }

        val bi = ctx.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (bi != null) {
            val level = bi.getIntExtra("level", -1)
            val scale = bi.getIntExtra("scale", 100)
            val status = bi.getIntExtra("status", -1)
            val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val charging = status == 2 || status == 5
            if (pct in 0..20 && !charging && !batteryWarned) {
                batteryWarned = true
                out.append("Your battery is at $pct percent. You may want to charge it. ")
            }
            if (pct > 25 || charging) batteryWarned = false
        }

        if (ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) {
            val start = System.currentTimeMillis()
            val end = start + 10L * 60L * 1000L
            val b = android.provider.CalendarContract.Instances.CONTENT_URI.buildUpon()
            android.content.ContentUris.appendId(b, start)
            android.content.ContentUris.appendId(b, end)
            val c = ctx.contentResolver.query(
                b.build(),
                arrayOf(
                    android.provider.CalendarContract.Instances.TITLE,
                    android.provider.CalendarContract.Instances.BEGIN,
                    android.provider.CalendarContract.Instances.ALL_DAY
                ),
                null,
                null,
                null
            )
            c?.use {
                while (it.moveToNext()) {
                    val begin = it.getLong(1)
                    if (it.getInt(2) == 1 || begin < start - 60000L) continue
                    val title = it.getString(0) ?: "An event"
                    val key = title + begin
                    if (eventsAnnounced.add(key)) {
                        val mins = Math.max(1L, (begin - start) / 60000L)
                        out.append("$title starts in about $mins minutes. ")
                    }
                }
            }
        }
        return out.toString().trim()
    }
}
