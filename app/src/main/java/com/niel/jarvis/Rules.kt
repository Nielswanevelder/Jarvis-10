package com.niel.jarvis

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Telephony
import android.service.notification.StatusBarNotification
import android.telephony.PhoneNumberUtils
import android.telephony.SmsManager
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

// ===== (was Rules.kt) =====
/** Notification rules: matches incoming notifications and queues the rule's action for Brain to run. */
object RuleQueue {
    val lock = Any()

    fun onNotification(ctx: Context, sbn: StatusBarNotification) {
        if (sbn.packageName == ctx.packageName || sbn.isOngoing) return
        if (sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val prefs = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
        synchronized(lock) {
            val rules = try { JSONArray(prefs.getString("rules", "[]")) } catch (e: Exception) { return }
            if (rules.length() == 0) return
            val title = sbn.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
            val app = try {
                ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
            } catch (e: Exception) {
                sbn.packageName
            }
            val hay = "$app $title ${sbn.packageName}".lowercase()
            val now = System.currentTimeMillis()
            var queue: JSONArray? = null
            var changed = false
            for (i in 0 until rules.length()) {
                val r = rules.getJSONObject(i)
                if (r.optString("kind") != "notification") continue
                val v = r.optString("value").trim().lowercase()
                if (v.isEmpty() || !hay.contains(v)) continue
                if (now - r.optLong("last", 0L) < 60_000L) continue // one run per minute per rule
                val q = queue ?: (try { JSONArray(prefs.getString("rule_queue", "[]")) } catch (e: Exception) { JSONArray() }).also { queue = it }
                q.put(r.optString("action"))
                r.put("last", now)
                changed = true
            }
            if (changed) prefs.edit().putString("rules", rules.toString()).putString("rule_queue", queue.toString()).apply()
        }
    }
}

// ===== (was AutoReply.kt) =====
/*
 * Jarvis answering service.
 * If someone texts you (SMS or a 1-on-1 WhatsApp chat) and you haven't answered within
 * DELAY_MINUTES, Jarvis sends them MESSAGE. One auto-reply per person per COOLDOWN_HOURS.
 * Off by default: say "Jarvis, answering service on".
 */
object AutoReplyConfig {
    const val DELAY_MINUTES = 10L
    const val COOLDOWN_HOURS = 6L
    const val MARKER = "Jarvis:"
    const val MESSAGE =
        "Jarvis: Welkom to Jarvis answering service. Niël has fallen asleep or is very busy."
    const val TAG = "JarvisAutoReply"
}

object AutoReply {
    const val CH_SMS = "sms"
    const val CH_WA = "wa"
    private val WA_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")

    // Latest WhatsApp "Reply" action per chat. Needs the app process alive, which the
    // "Jarvis is listening" foreground service normally guarantees.
    private val waActions = ConcurrentHashMap<String, Notification.Action>()

    private fun prefs(c: Context) = c.getSharedPreferences("jarvis_autoreply", Context.MODE_PRIVATE)
    fun isEnabled(c: Context) = prefs(c).getBoolean("enabled", false)
    fun setEnabled(c: Context, on: Boolean) = prefs(c).edit().putBoolean("enabled", on).apply()
    private fun lastReply(c: Context, id: String) = prefs(c).getLong("last_$id", 0L)
    private fun markReplied(c: Context, id: String) =
        prefs(c).edit().putLong("last_$id", System.currentTimeMillis()).apply()

    /** Used by the "answering_service" tool and the offline command. */
    fun setFromCommand(ctx: Context, state: String): String {
        val s = state.lowercase().trim()
        return when {
            s == "off" || s == "uit" || s == "false" -> {
                setEnabled(ctx, false); "Answering service is off."
            }
            s == "on" || s == "aan" || s == "true" -> {
                val missing = missingSmsPermissions(ctx)
                val e = prefs(ctx).edit()
                prefs(ctx).all.keys.filter { it.startsWith("last_") }.forEach { e.remove(it) }
                e.apply()
                setEnabled(ctx, true)
                if (missing.isEmpty()) "Answering service is on."
                else "Answering service is on, but I still need SMS permission for texts. Allow it in settings."
            }
            else -> "Say answering service on, or off."
        }
    }

    fun missingSmsPermissions(ctx: Context) = listOf(
        Manifest.permission.RECEIVE_SMS,
        Manifest.permission.READ_SMS,
        Manifest.permission.SEND_SMS
    ).filter { ctx.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    /* ---------------- hooks called from NotifService ---------------- */

    fun onNotification(ctx: Context, sbn: StatusBarNotification) {
        if (sbn.packageName !in WA_PACKAGES) return
        if (!isEnabled(ctx)) return
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val extras = n.extras
        if (extras.getBoolean("android.isGroupConversation")) return // skip group chats
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        if (title == "WhatsApp") return // "3 new messages" summary
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        val reply = n.actions?.firstOrNull { !it.remoteInputs.isNullOrEmpty() } ?: return

        val key = chatKey(sbn)
        waActions[key] = reply
        onIncoming(ctx, CH_WA, key, title, text)
    }

    /** Notification gone = you opened, answered or dismissed that chat, so stay quiet. */
    private fun chatKey(sbn: StatusBarNotification): String {
        val t = sbn.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        return sbn.packageName + "|" + t.replace(Regex("\\s*\\(\\d+ [^)]*\\)"), "").trim()
    }

    /** If the app was restarted, find the chat's Reply button again in the notification shade. */
    private fun findReply(key: String): Notification.Action? = try {
        NotifService.instance?.activeNotifications?.filter { chatKey(it) == key }
            ?.firstNotNullOfOrNull { n -> n.notification.actions?.firstOrNull { !it.remoteInputs.isNullOrEmpty() } }
    } catch (e: Exception) {
        null
    }

    fun onNotificationRemoved(ctx: Context, sbn: StatusBarNotification) {
        if (sbn.packageName !in WA_PACKAGES) return
        val title = sbn.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        cancel(ctx, CH_WA, chatKey(sbn))
    }

    /* ---------------- timer ---------------- */

    fun onIncoming(ctx: Context, channel: String, key: String, address: String, text: String) {
        if (!isEnabled(ctx)) return
        if (text.startsWith(AutoReplyConfig.MARKER)) return // other auto-reply: avoid loops
        if (!isReplyable(channel, address)) return
        Focus.noteSender(ctx, address)
        if (Vips.contains(ctx, address)) return
        if (inCooldown(ctx, channel, key)) return
        // Timer already running for this chat? Keep it; don't restart on every new message.
        if (pendingIntent(ctx, channel, key, address, 0L, PendingIntent.FLAG_NO_CREATE) != null) return

        val now = System.currentTimeMillis()
        val pi = pendingIntent(ctx, channel, key, address, now, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        ctx.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP, now + AutoReplyConfig.DELAY_MINUTES * 60_000L, pi
        )
        Log.d(AutoReplyConfig.TAG, "timer started for $channel/$key")
    }

    fun cancel(ctx: Context, channel: String, key: String) {
        val pi = pendingIntent(ctx, channel, key, "", 0L, PendingIntent.FLAG_NO_CREATE) ?: return
        ctx.getSystemService(AlarmManager::class.java).cancel(pi)
        pi.cancel()
    }

    /** Runs when the 10 minutes are up. */
    fun fire(ctx: Context, channel: String, key: String, address: String, since: Long) {
        cancel(ctx, channel, key) // clear the finished timer so the next message can start a new one
        if (!isEnabled(ctx)) return
        if (inCooldown(ctx, channel, key)) return
        val sent = when (channel) {
            CH_SMS -> if (userRepliedBySms(ctx, address, since)) false else sendSms(ctx, address)
            CH_WA -> (waActions.remove(key) ?: findReply(key))?.let { sendWhatsApp(ctx, it) } ?: false
            else -> false
        }
        if (sent) {
            markReplied(ctx, "$channel|$key")
            alert(ctx, "Answering service", "I sent your busy message to " + key.substringAfter('|'))
        }
    }

    /* ---------------- internals ---------------- */

    private fun isReplyable(channel: String, address: String): Boolean {
        if (channel == CH_WA) return true
        // Skip alphanumeric senders and short codes (banks, 2FA, promos).
        return address.none { it.isLetter() } && address.count { it.isDigit() } >= 7
    }

    private fun inCooldown(ctx: Context, channel: String, key: String) =
        System.currentTimeMillis() - lastReply(ctx, "$channel|$key") <
            AutoReplyConfig.COOLDOWN_HOURS * 3_600_000L

    private fun pendingIntent(
        ctx: Context, channel: String, key: String, address: String, since: Long, flag: Int
    ): PendingIntent? {
        val intent = Intent(ctx, AutoReplyAlarmReceiver::class.java).apply {
            // data makes each chat's PendingIntent unique (extras are ignored when matching)
            data = Uri.parse("jarvis://autoreply/$channel/${Uri.encode(key)}")
            putExtra("channel", channel)
            putExtra("key", key)
            putExtra("address", address)
            putExtra("since", since)
        }
        return PendingIntent.getBroadcast(ctx, 0, intent, flag or PendingIntent.FLAG_IMMUTABLE)
    }

    /** True if you texted that person after their message arrived. */
    private fun userRepliedBySms(ctx: Context, address: String, since: Long): Boolean {
        if (ctx.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return false
        ctx.contentResolver.query(
            Telephony.Sms.Sent.CONTENT_URI,
            arrayOf(Telephony.Sms.ADDRESS),
            "${Telephony.Sms.DATE} > ?",
            arrayOf(since.toString()),
            null
        )?.use { c ->
            while (c.moveToNext()) {
                if (PhoneNumberUtils.compare(c.getString(0) ?: "", address)) return true
            }
        }
        return false
    }

    private fun sendSms(ctx: Context, address: String): Boolean {
        if (ctx.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return false
        return try {
            @Suppress("DEPRECATION")
            val sm = if (Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java)
            else SmsManager.getDefault()
            sm.sendMultipartTextMessage(address, null, sm.divideMessage(ReplyText.get(ctx)), null, null)
            true
        } catch (e: Exception) {
            Log.e(AutoReplyConfig.TAG, "SMS send failed", e); false
        }
    }

    private fun sendWhatsApp(ctx: Context, action: Notification.Action): Boolean = try {
        val inputs = action.remoteInputs
        val results = Bundle()
        inputs.forEach { results.putCharSequence(it.resultKey, ReplyText.get(ctx)) }
        val fill = Intent()
        RemoteInput.addResultsToIntent(inputs, fill, results)
        action.actionIntent.send(ctx, 0, fill)
        true
    } catch (e: Exception) {
        Log.e(AutoReplyConfig.TAG, "WhatsApp reply failed", e); false
    }
}

/** Incoming SMS. */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val from = msgs.firstOrNull()?.originatingAddress ?: return
        val body = msgs.joinToString("") { it.messageBody ?: "" }
        AutoReply.onIncoming(ctx.applicationContext, AutoReply.CH_SMS, from, from, body)
    }
}

/** Fires when a chat's 10 minutes are up. */
class AutoReplyAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val channel = intent.getStringExtra("channel") ?: return
        val key = intent.getStringExtra("key") ?: return
        val address = intent.getStringExtra("address") ?: ""
        val since = intent.getLongExtra("since", 0L)
        val result = goAsync()
        Thread {
            try {
                AutoReply.fire(ctx.applicationContext, channel, key, address, since)
            } finally {
                result.finish()
            }
        }.start()
    }
}

// ===== (was BrainExtras.kt) =====
// Jarvis features that live outside Brain.kt so that no single file passes GitHub's 100,000 character editor limit.

private val ruleBacklog = java.util.concurrent.ConcurrentLinkedDeque<String>()

internal fun Brain.ruleLabel(r: JSONObject): String {
    val action = r.optString("action")
    return when (r.optString("kind")) {
        "time" -> "at " + r.optString("value") + ": " + action
        "notification" -> "when a notification from " + r.optString("value") + " arrives: " + action
        else -> "when you arrive home: $action"
    }
}

internal fun Brain.listRules(): String {
    val a = rulesArray()
    if (a.length() == 0) return "You have no automatic rules."
    val sb = StringBuilder()
    for (i in 0 until a.length()) sb.append(i + 1).append(". ").append(ruleLabel(a.getJSONObject(i))).append(". ")
    return sb.toString().trim()
}

internal fun Brain.removeRule(which: String): String {
    val w = which.trim().lowercase()
    if (w.isEmpty()) return "Which rule should I remove?"
    synchronized(RuleQueue.lock) {
        val a = rulesArray()
        val num = w.toIntOrNull()
        var idx = -1
        if (num != null) {
            if (num < 1 || num > a.length()) return "There is no rule number $num."
            idx = num - 1
        } else {
            for (i in 0 until a.length()) {
                if (ruleLabel(a.getJSONObject(i)).lowercase().contains(w)) { idx = i; break }
            }
        }
        if (idx < 0) return "I could not find a rule like that."
        val label = ruleLabel(a.getJSONObject(idx))
        a.remove(idx)
        prefs.edit().putString("rules", a.toString()).apply()
        return "Removed the rule: $label."
    }
}

internal fun Brain.currentSsid(): String {
    return try {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        @Suppress("DEPRECATION")
        val raw = wm.connectionInfo?.ssid ?: ""
        val t = raw.trim('"')
        if (t == "<unknown ssid>" || t == "0x") "" else t
    } catch (e: Exception) {
        ""
    }
}

internal fun Brain.setHomeWifi(): String {
    val s = currentSsid()
    if (s.isEmpty()) return "I could not read the Wi-Fi name. Connect to your home Wi-Fi and make sure location permission is allowed."
    prefs.edit().putString("home_ssid", s).apply()
    return "Saved $s as your home network."
}


/** Actions of rules that are due right now (time, arriving home, and queued notification rules). */
fun Brain.dueRuleActions(): List<String> {
    val out = ArrayList<String>()
    synchronized(RuleQueue.lock) {
        val rules = rulesArray()
        val queue = try { JSONArray(prefs.getString("rule_queue", "[]")) } catch (e: Exception) { JSONArray() }
        if (rules.length() == 0 && queue.length() == 0) return out
        val now = java.util.Calendar.getInstance()
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now.time)
        val nowMin = now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE)

        var hasHome = false
        for (i in 0 until rules.length()) if (rules.getJSONObject(i).optString("kind") == "home") hasHome = true
        var arrived = false
        if (hasHome) {
            val home = prefs.getString("home_ssid", "") ?: ""
            val ssid = currentSsid()
            val nowHome = home.isNotEmpty() && ssid == home
            if (!homeInit) {
                homeInit = true
                atHome = nowHome
            } else {
                arrived = nowHome && !atHome
                atHome = nowHome
            }
        }

        var changed = false
        for (i in 0 until rules.length()) {
            val r = rules.getJSONObject(i)
            val action = r.optString("action")
            when (r.optString("kind")) {
                "time" -> {
                    val v = r.optString("value")
                    if (v.length == 5) {
                        val target = (v.substring(0, 2).toIntOrNull() ?: 0) * 60 + (v.substring(3, 5).toIntOrNull() ?: 0)
                        val last = r.optLong("last", 0L)
                        val lastDay = if (last > 0L) java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date(last)) else ""
                        if (nowMin - target in 0..10 && lastDay != today) {
                            out.add(action)
                            r.put("last", System.currentTimeMillis())
                            changed = true
                        }
                    }
                }
                "home" -> if (arrived) {
                    out.add(action)
                    r.put("last", System.currentTimeMillis())
                    changed = true
                }
            }
        }
        for (i in 0 until queue.length()) out.add(queue.optString(i))
        val edit = prefs.edit()
        if (queue.length() > 0) edit.remove("rule_queue")
        if (changed) edit.putString("rules", rules.toString())
        edit.apply()
    }
    return out
}

/** Called from the background service tick: carries out due rules one at a time. */
fun Brain.runDueRules(speak: (String) -> Unit) {
    for (a in dueRuleActions()) if (a.isNotBlank()) ruleBacklog.add(a)
    nextRule(speak)
}

internal fun Brain.nextRule(speak: (String) -> Unit) {
    val a = ruleBacklog.pollFirst() ?: return
    if (busy) {
        ruleBacklog.addFirst(a)
        ui.postDelayed({ nextRule(speak) }, 4000)
        return
    }
    ask(a) { r ->
        speak(r)
        ui.postDelayed({ nextRule(speak) }, 2000)
    }
}

// ---- custom skills ----

internal fun Brain.skillsObj(): JSONObject {
    return try { JSONObject(prefs.getString("skills", "{}") ?: "{}") } catch (e: Exception) { JSONObject() }
}

internal fun Brain.teachSkill(name: String, steps: String): String {
    val n = name.trim().lowercase()
    if (n.isEmpty() || steps.isBlank()) return "Tell me the command name and what it should do."
    val o = skillsObj()
    o.put(n, steps.trim())
    prefs.edit().putString("skills", o.toString()).apply()
    return "Learned. When you say \"$n\", I will ${steps.trim()}."
}

internal fun Brain.forgetSkill(name: String): String {
    val n = name.trim().lowercase()
    if (n.isEmpty()) return "Which command should I forget?"
    val o = skillsObj()
    val k = o.keys().asSequence().firstOrNull { it == n } ?: o.keys().asSequence().firstOrNull { it.contains(n) }
        ?: return "I do not know a command called $name."
    o.remove(k)
    prefs.edit().putString("skills", o.toString()).apply()
    return "Forgotten: $k."
}

internal fun Brain.listSkills(): String {
    val o = skillsObj()
    if (o.length() == 0) return "You have not taught me any custom commands yet."
    return "I know these commands: " + o.keys().asSequence().joinToString(", ") + "."
}

internal fun Brain.skillsText(): String {
    val o = skillsObj()
    if (o.length() == 0) return ""
    val parts = o.keys().asSequence().map { "\"" + it + "\" means " + o.optString(it) }.joinToString("; ")
    return " The user has taught you custom commands. When the user says one of them, carry it out with your tools: " + parts.take(1500) + "."
}

// ---- learned memory ----

internal fun Brain.learnedText(): String {
    val l = (prefs.getString("learned", "") ?: "").trim()
    return if (l.isEmpty()) "" else " What you have learned about the user over time: $l"
}

internal fun Brain.learnedRead(): String {
    val l = (prefs.getString("learned", "") ?: "").trim()
    return if (l.isEmpty()) "I have not learned anything about you yet." else "Here is what I have learned. " + l.replace("\n", ". ")
}

internal fun Brain.updateLearned(key: String) {
    try {
        if (model == null) model = pickModel(key)
        val sb = StringBuilder()
        for (i in maxOf(0, history.length() - 12) until history.length()) {
            val m = history.getJSONObject(i)
            if (m.optString("role") == "user") sb.append("- ").append(m.optString("content").take(300)).append("\n")
        }
        if (sb.isEmpty()) return
        val old = (prefs.getString("learned", "") ?: "").trim()
        val sys = "You keep a short private profile of the user for a voice assistant. Given the current profile and the user's recent messages, return an updated profile of at most 8 short lines about lasting preferences, habits, interests and routines. Never include passwords, payment details, ID numbers, health details or other sensitive data. Keep useful old lines and drop outdated ones. Reply with only the lines."
        val msgs = JSONArray()
            .put(JSONObject().put("role", "system").put("content", sys))
            .put(JSONObject().put("role", "user").put("content", "Current profile:\n" + (if (old.isEmpty()) "(empty)" else old) + "\n\nRecent messages:\n" + sb))
        val body = JSONObject().put("model", model).put("max_tokens", 250).put("messages", msgs)
        val resp = http("https://api.groq.com/openai/v1/chat/completions", key, body.toString())
        val text = JSONObject(resp).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "").trim()
        if (text.isNotEmpty()) prefs.edit().putString("learned", text.take(800)).apply()
    } catch (e: Exception) {
    }
}

// ---- interpreter ----

internal fun Brain.startInterpreter(a: String, b: String): String {
    if (a.isBlank() || b.isBlank()) return "Which two languages should I interpret between?"
    interpA = Pair(a.trim(), langTag(a))
    interpB = Pair(b.trim(), langTag(b))
    return "Interpreter mode is on between ${a.trim()} and ${b.trim()}. Say stop interpreting to end it."
}

internal fun Brain.interpret(key: String, q: String, ia: Pair<String, String>, ib: Pair<String, String>): Pair<String, String>? {
    if (model == null) model = pickModel(key)
    val sys = "You are a live interpreter between ${ia.first} (A) and ${ib.first} (B). If the user's message is in ${ia.first}, translate it into ${ib.first}. If it is in ${ib.first}, translate it into ${ia.first}. Reply in exactly this format: the first line is A or B, the language you translated into; the following lines are only the translation, with no comments."
    val msgs = JSONArray()
        .put(JSONObject().put("role", "system").put("content", sys))
        .put(JSONObject().put("role", "user").put("content", q))
    val body = JSONObject().put("model", model).put("max_tokens", 300).put("messages", msgs)
    val resp = http("https://api.groq.com/openai/v1/chat/completions", key, body.toString())
    val raw = JSONObject(resp).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "").trim()
    val nl = raw.indexOf('\n')
    val first = if (nl > 0) raw.substring(0, nl).trim().uppercase() else ""
    val text: String
    val tag: String
    if (first == "A" || first == "B") {
        text = raw.substring(nl + 1).trim()
        tag = if (first == "A") ia.second else ib.second
    } else {
        text = raw
        tag = ib.second
    }
    return if (text.isEmpty()) null else Pair(text, tag)
}

// ---- chess by voice (shares the board with the Chess screen) ----

internal fun Brain.chessChanged() {
    ui.post { onChessChanged?.invoke() }
}

internal fun Brain.chessOpen(): String {
    ui.post { onChessOpen?.invoke() }
    return "Opening the chess board."
}

internal fun Brain.chessNew(color: String, level: Int, players: String): String {
    val g = ChessGame.shared
    g.reset()
    val two = players.lowercase().let { it.contains("two") || it == "2" }
    if (two) {
        g.vsComputer = false
        g.humanWhite = true
    } else {
        g.vsComputer = true
        g.level = level.coerceIn(1, 3)
        g.humanWhite = !color.lowercase().contains("black")
    }
    ui.post { onChessOpen?.invoke() }
    if (g.vsComputer && !g.humanWhite) {
        val m = g.bestMove(g.level)
        if (m != null) {
            g.play(m)
            chessChanged()
            return "New game. You are black. I open with " + g.lastSpoken() + "."
        }
    }
    chessChanged()
    return if (two) "New two player game. White to move." else "New game. You are " + (if (g.humanWhite) "white" else "black") + ", level " + g.level + ". Your move."
}

internal fun Brain.chessMove(move: String): String {
    val g = ChessGame.shared
    if (g.isOver()) return g.status().ifEmpty { "The game is over. Start a new one." }
    if (g.vsComputer && g.white != g.humanWhite) return "It is not the user's turn yet."
    val m = g.parseMove(move)
    if (m == null) {
        val legal = g.legalMoves().map { g.sanOf(it) }
        return "I could not read that move. Legal moves: " + legal.joinToString(", ")
    }
    if (!g.play(m)) return "That move is not legal."
    val mine = g.lastSpoken()
    chessChanged()
    val st = g.status()
    if (st.isNotEmpty() && st != "Check.") return "You played $mine. $st"
    if (!g.vsComputer) return "Played $mine." + (if (st == "Check.") " Check." else "") + (if (g.white) " White to move." else " Black to move.")
    val r = g.bestMove(g.level) ?: return "You played $mine."
    g.play(r)
    chessChanged()
    val st2 = g.status()
    val extra = if (st2.isNotEmpty() && st2 != "Check.") " $st2" else if (st2 == "Check.") " Check." else ""
    return "You played $mine. I play " + g.lastSpoken() + "." + extra
}

internal fun Brain.chessHint(): String {
    val g = ChessGame.shared
    if (g.isOver()) return g.status().ifEmpty { "The game is over." }
    val m = g.bestWithScore(3).first ?: return "I have no suggestion."
    return "A good move is " + g.sanOf(m) + "."
}

internal fun Brain.chessExplain(): String {
    return ChessGame.shared.coachContext()
}

internal fun Brain.chessUndo(): String {
    val g = ChessGame.shared
    if (g.plies() == 0) return "There is nothing to take back."
    g.undo()
    if (g.vsComputer && g.white != g.humanWhite && g.plies() > 0) g.undo()
    chessChanged()
    return "Move taken back."
}

// ===== (was BrainTools.kt) =====
// The list of tools Jarvis can call (moved out of Brain.kt to keep that file small).

internal fun tool(name: String, desc: String, vararg params: String): JSONObject {
    val props = JSONObject()
    val req = JSONArray()
    for (raw in params) {
        val p = raw.removeSuffix("?")
        val numeric = p == "seconds" || p == "hour" || p == "minute" || p == "minutes" || p == "amount" || p == "quantity" || p == "value" || p == "days" || p == "level" || p == "percent"
        props.put(p, JSONObject().put("type", if (numeric) "number" else "string"))
        if (!raw.endsWith("?")) req.put(p)
    }
    val fn = JSONObject()
        .put("name", name)
        .put("description", desc)
        .put("parameters", JSONObject().put("type", "object").put("properties", props).put("required", req))
    return JSONObject().put("type", "function").put("function", fn)
}

internal fun Brain.toolDefs(): JSONArray {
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
    a.put(tool("torch", "Turn the phone flashlight on or off. State is on or off.", "state"))
    a.put(tool("find_phone", "Ring the phone loudly for 30 seconds so the user can find it, even on silent."))
    a.put(tool("stop_ringing", "Stop the find my phone ringing."))
    a.put(tool("set_do_not_disturb", "Silence the phone with Do Not Disturb, or turn it off. Use for silence, mute, quiet and do not disturb requests. State is on or off. Minutes is how long it stays on, or 0 until turned off.", "state", "minutes?"))
    a.put(tool("battery_status", "Report the battery level, whether it is charging, and the free storage space."))
    a.put(tool("next_alarm", "Say when the next alarm will ring and how long until then."))
    a.put(tool("next_meeting", "Say what the next calendar event is and how long until it starts."))
    a.put(tool("set_volume", "Change the phone volume. Stream is media, ring, alarm or call. Action is up, down, mute, unmute or max. Percent is an exact level from 0 to 100 if the user gives one.", "stream?", "action?", "percent?"))
    a.put(tool("media_control", "Control the music or video that is playing. Action is play, pause, next or previous.", "action"))
    a.put(tool("set_brightness", "Change the screen brightness. Action is up, down or max. Percent is an exact level from 0 to 100 if the user gives one.", "action?", "percent?"))
    a.put(tool("screen_action", "Lock the phone or take a screenshot. Action is lock or screenshot.", "action"))
    a.put(tool("connection_panel", "Open the Wi-Fi or Bluetooth controls so the user can switch them. Which is wifi or bluetooth.", "which"))
    a.put(tool("scan_text", "Take a photo of a letter, sign or page and read the text aloud, or translate it. translate_to is a language name, only if the user wants a translation.", "translate_to?"))
    a.put(tool("start_meeting", "Start recording a meeting, lecture or conversation to summarise later."))
    a.put(tool("stop_meeting", "Stop the meeting recording and write the summary."))
    a.put(tool("meeting_summary", "Read the summary of the last recorded meeting."))
    a.put(tool("remember_person", "Remember a person the user met: their name and details such as where and what they like.", "name", "details"))
    a.put(tool("find_person", "Look up people the user met, by name, place or detail.", "query"))
    a.put(tool("send_later", "Send a text message later at a set time. Hour is 24 hour clock.", "name", "message", "hour", "minute"))
    a.put(tool("save_place", "Save the current location under a name such as shop, work or gym.", "place"))
    a.put(tool("remind_at_place", "Remind the user of something when they arrive at a saved place.", "place", "text"))
    a.put(tool("call_me", "Phone the user from Jarvis's own number and speak a message to them. Use when the user says call me.", "message"))
    a.put(tool("morning_routine", "Use when the user says good morning: weather, meetings, messages, reminders, then music."))
    a.put(tool("catch_up", "Short summary of messages and notifications. Use for: what did I miss, catch me up."))
    a.put(tool("set_language", "Switch the language Jarvis listens and speaks in. Language is afrikaans or english (praat Afrikaans, praat Engels).", "language"))
    a.put(tool("start_focus", "Focus or study mode: silence the phone, auto reply, and report who messaged afterwards. Reason is a word such as studying or in class.", "minutes?", "reason?"))
    a.put(tool("end_focus", "Stop focus mode and say who messaged."))
    a.put(tool("set_auto_reply", "Change what the answering service sends, for example I am driving. Use default to restore.", "message"))
    a.put(tool("add_vip", "Add a person to the VIP list so they never get auto replies.", "name"))
    a.put(tool("remove_vip", "Remove a person from the VIP list.", "name"))
    a.put(tool("homework_help", "Photograph a homework question and explain it step by step."))
    a.put(tool("bedtime_summary", "Use at bedtime: tomorrow's calendar, the next alarm and battery level."))
    a.put(tool("suggest_replies", "Suggest three short replies to the last message Jarvis read out, and read them aloud."))
    a.put(tool("send_suggested_reply", "Send one of the suggested replies. Choice is one, two or three.", "choice"))
    a.put(tool("share_list", "Text the user's shopping or to-do list to a contact by SMS. List is shopping or todo. Name is the contact.", "list", "name"))
    a.put(tool("answering_service", "Turn the answering service on or off. When on, Jarvis texts back anyone the user has not answered within 10 minutes (SMS and WhatsApp). State is on or off.", "state"))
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
    a.put(tool("read_screen", "Read the text and buttons currently on the phone screen. Needs screen control to be enabled."))
    a.put(tool("click_on", "Press a button or item on the screen by its visible text.", "text"))
    a.put(tool("type_text", "Type text into the text box on the screen.", "text"))
    a.put(tool("scroll_screen", "Scroll the screen. Direction is down or up.", "direction"))
    a.put(tool("system_button", "Press a system button: back, home, recents, notifications or quick settings.", "which"))
    a.put(tool("wait_seconds", "Wait a few seconds, for example for an app to open.", "seconds"))
    a.put(tool("confirm_screen_action", "Press the button that was held back. Only call this after the user has said confirm in a new message."))
    a.put(tool("web_search", "Search the web and get the top results with short snippets.", "query"))
    a.put(tool("read_webpage", "Read the text of a web page from its address.", "url"))
    a.put(tool("add_rule", "Create an automatic rule that runs while Background mode is on. Trigger is time, notification or home. Detail is a 24 hour time like 22:00, or the name of the person or app for notification, or empty for home. Action is a command Jarvis should carry out.", "trigger", "detail?", "action"))
    a.put(tool("list_rules", "List the automatic rules."))
    a.put(tool("remove_rule", "Remove an automatic rule by its number or a word from it.", "which"))
    a.put(tool("set_home_wifi", "Save the Wi-Fi network the phone is connected to right now as the home network."))
    a.put(tool("teach_skill", "Teach Jarvis a custom command. Name is what the user will say and steps is what to do, in plain words.", "name", "steps"))
    a.put(tool("forget_skill", "Forget a custom command.", "name"))
    a.put(tool("list_skills", "List the custom commands Jarvis has been taught."))
    a.put(tool("start_interpreter", "Start live interpreter mode between two languages.", "language_a", "language_b"))
    a.put(tool("stop_interpreter", "Stop live interpreter mode."))
    a.put(tool("show_learned_memory", "Read out what Jarvis has learned about the user."))
    a.put(tool("clear_learned_memory", "Forget everything Jarvis has automatically learned about the user."))
    a.put(tool("decline_call", "Decline or hang up the phone call that is ringing right now."))
    a.put(tool("set_title", "Set how to address the user. The title is sir or miss.", "title"))
    a.put(tool("forget_conversation", "Forget the saved conversation history and clear the chat."))
    a.put(tool("set_email", "Save the user's email address for emailing notes to themselves.", "address"))
    a.put(tool("email_me", "Open an email to the user with their notes, lists, facts or conversation so they are saved in Gmail. What is notes, lists, conversation or everything.", "what?"))
    a.put(tool("chess_open", "Open the chess board on the screen."))
    a.put(tool("chess_new", "Start a new chess game. Color is white or black for the user. Level is 1 easy, 2 medium or 3 hard. Players is one or two.", "color?", "level?", "players?"))
    a.put(tool("chess_move", "Play the user's chess move, for example e4, knight to f3 or castle kingside. Jarvis replies automatically.", "move"))
    a.put(tool("chess_hint", "Suggest a good chess move for the side to move."))
    a.put(tool("chess_explain", "Get the facts about the current chess position so you can coach the user."))
    a.put(tool("chess_undo", "Take back the last chess move."))
    return a
}

// ===== (was Helpers.kt) =====
// Self-contained helpers moved out of Brain.kt (web reading/search and the calculator parser).

internal fun getTextLimited(url: String): String {
    val c = URL(url).openConnection() as HttpURLConnection
    c.connectTimeout = 15000
    c.readTimeout = 15000
    c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) Jarvis/1.0")
    return c.inputStream.bufferedReader().use {
        val sb = StringBuilder()
        val buf = CharArray(8192)
        var total = 0
        while (total < 400000) {
            val n = it.read(buf)
            if (n < 0) break
            sb.append(buf, 0, n)
            total += n
        }
        sb.toString()
    }
}

internal fun stripHtml(html: String): String {
    var t = html.replace(Regex("(?is)<(script|style|noscript)[^>]*>.*?</\\1>"), " ")
    t = t.replace(Regex("(?s)<[^>]+>"), " ")
    t = t.replace("&nbsp;", " ").replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
    return t.replace(Regex("\\s+"), " ").trim()
}

internal fun readWebpage(url: String): String {
    if (!url.startsWith("http")) return "That is not a web address."
    val t = stripHtml(getTextLimited(url))
    return if (t.isEmpty()) "The page had no readable text." else t.take(3000)
}

internal fun webSearch(q: String): String {
    if (q.isBlank()) return "What should I search for?"
    val html = getTextLimited("https://html.duckduckgo.com/html/?q=" + Uri.encode(q))
    val links = Regex("class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL).findAll(html).toList()
    val snips = Regex("class=\"result__snippet\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL).findAll(html).toList()
    if (links.isEmpty()) return "I could not search the web right now. Try Wikipedia instead."
    val sb = StringBuilder()
    for (i in 0 until minOf(4, links.size)) {
        var href = links[i].groupValues[1]
        val m = Regex("uddg=([^&]+)").find(href)
        if (m != null) href = java.net.URLDecoder.decode(m.groupValues[1], "UTF-8")
        val title = stripHtml(links[i].groupValues[2])
        val snip = if (i < snips.size) stripHtml(snips[i].groupValues[1]) else ""
        sb.append(i + 1).append(". ").append(title).append(": ").append(snip).append(" (").append(href).append(")\n")
    }
    return sb.toString()
}

internal class ExprParser(val s: String) {
    var i = 0

    fun parse(): Double {
        val v = expr()
        skip()
        if (i < s.length) throw Exception("I could not read that expression")
        return v
    }

    internal fun skip() {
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
