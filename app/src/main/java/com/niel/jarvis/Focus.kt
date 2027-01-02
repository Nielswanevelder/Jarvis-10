package com.niel.jarvis

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.PhoneNumberUtils
import org.json.JSONArray
import org.json.JSONObject

private fun store(ctx: Context) = ctx.getSharedPreferences("jarvis_focus", Context.MODE_PRIVATE)

/** The text the answering service sends. It always starts with "Jarvis:" so two bots cannot loop. */
object ReplyText {
    fun get(ctx: Context): String = store(ctx).getString("reply", null) ?: AutoReplyConfig.MESSAGE

    fun set(ctx: Context, message: String): String {
        val m = message.trim()
        if (m.isEmpty() || m.lowercase() == "default") {
            store(ctx).edit().remove("reply").apply()
            return "Back to the usual busy message."
        }
        val full = "Jarvis: " + m.removePrefix("Jarvis:").trim()
        store(ctx).edit().putString("reply", full).apply()
        return "The auto reply now says: $full"
    }
}

/** People who never get the automatic reply. */
object Vips {
    private fun all(ctx: Context) = try { JSONArray(store(ctx).getString("vips", "[]")) } catch (e: Exception) { JSONArray() }

    fun add(ctx: Context, name: String, number: String?): String {
        if (name.isBlank()) return "Who should I add?"
        val a = all(ctx).put(JSONObject().put("name", name.trim()).put("number", number ?: ""))
        store(ctx).edit().putString("vips", a.toString()).apply()
        return "${name.trim()} is on your VIP list and will not get auto replies. To let their calls ring through quiet time, star them in your contacts."
    }

    fun remove(ctx: Context, name: String): String {
        val a = all(ctx)
        val keep = JSONArray()
        for (i in 0 until a.length()) {
            val v = a.getJSONObject(i)
            if (!v.optString("name").equals(name.trim(), true)) keep.put(v)
        }
        store(ctx).edit().putString("vips", keep.toString()).apply()
        return if (keep.length() < a.length()) "Removed $name from your VIP list." else "$name is not on your VIP list."
    }

    /** sender is a phone number (SMS) or a chat name (WhatsApp). */
    fun contains(ctx: Context, sender: String): Boolean {
        val a = all(ctx)
        return (0 until a.length()).any { i ->
            val v = a.getJSONObject(i)
            val number = v.optString("number")
            sender.equals(v.optString("name"), true) || (number.isNotEmpty() && PhoneNumberUtils.compare(sender, number))
        }
    }
}

object Focus {
    private fun pending(ctx: Context) = PendingIntent.getBroadcast(ctx, 21, Intent(ctx, FocusReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)

    fun active(ctx: Context) = store(ctx).getBoolean("on", false)

    fun start(ctx: Context, minutes: Int, reason: String): String {
        if (active(ctx)) return "Focus mode is already on."
        val mins = if (minutes > 0) minutes else 60
        store(ctx).edit().putBoolean("on", true).putString("who", "[]")
            .putBoolean("replyWasOn", AutoReply.isEnabled(ctx)).putString("oldReply", store(ctx).getString("reply", null)).apply()
        ReplyText.set(ctx, "Niël is ${reason.ifBlank { "focusing" }} and will get back to you later.")
        AutoReply.setFromCommand(ctx, "on")
        val nm = ctx.getSystemService(NotificationManager::class.java)
        var quiet = "I could not silence the phone, because I need Do Not Disturb access."
        if (nm.isNotificationPolicyAccessGranted) {
            try {
                // starred contacts and repeat callers still ring
                nm.notificationPolicy = NotificationManager.Policy(
                    NotificationManager.Policy.PRIORITY_CATEGORY_CALLS or NotificationManager.Policy.PRIORITY_CATEGORY_REPEAT_CALLERS or NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS,
                    NotificationManager.Policy.PRIORITY_SENDERS_STARRED, NotificationManager.Policy.PRIORITY_SENDERS_STARRED)
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                quiet = "Your phone is quiet, except starred contacts and alarms."
            } catch (e: Exception) {
            }
        }
        ctx.getSystemService(AlarmManager::class.java)
            .setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + mins * 60_000L, pending(ctx))
        return "Focus mode is on for $mins minutes, with auto reply. $quiet"
    }

    fun noteSender(ctx: Context, sender: String) {
        if (!active(ctx)) return
        val a = try { JSONArray(store(ctx).getString("who", "[]")) } catch (e: Exception) { JSONArray() }
        if ((0 until a.length()).none { a.getString(it) == sender }) store(ctx).edit().putString("who", a.put(sender).toString()).apply()
    }

    fun end(ctx: Context): String {
        if (!active(ctx)) return "Focus mode is not on."
        val s = store(ctx)
        val a = try { JSONArray(s.getString("who", "[]")) } catch (e: Exception) { JSONArray() }
        val old = s.getString("oldReply", null)
        s.edit().putBoolean("on", false).putString("reply", old).apply()
        if (!s.getBoolean("replyWasOn", false)) AutoReply.setEnabled(ctx, false)
        ctx.getSystemService(AlarmManager::class.java).cancel(pending(ctx))
        try {
            ctx.getSystemService(NotificationManager::class.java).setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        } catch (e: Exception) {
        }
        val who = (0 until a.length()).joinToString(", ") { a.getString(it) }
        return "Focus mode is over. " + if (who.isEmpty()) "Nobody messaged you." else "These people messaged you: $who."
    }
}

class FocusReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (Focus.active(ctx)) alert(ctx, "Focus mode finished", Focus.end(ctx))
    }
}
