package com.niel.jarvis

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.telephony.SmsManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/** Sends only the tools that fit the request, so each call uses less of the Groq allowance. */
object ToolFilter {
    private val always = setOf("remember_fact", "open_app", "send_text", "call_contact", "reply_to_message", "set_alarm", "set_timer", "get_time", "web_search", "weather", "get_weather", "set_language", "catch_up", "morning_routine", "start_focus", "end_focus", "set_auto_reply", "homework_help", "bedtime_summary")
    private val synonyms = mapOf("dim" to "brightness", "louder" to "volume", "quieter" to "volume", "mute" to "volume", "silence" to "disturb", "silent" to "disturb",
        "quiet" to "disturb", "message" to "text", "sms" to "text", "song" to "music", "skip" to "music", "pause" to "music", "light" to "torch", "flashlight" to "torch",
        "met" to "person", "meet" to "person", "who" to "person", "when" to "remind", "picture" to "photo", "see" to "photo", "looking" to "photo", "meeting" to "meeting", "game" to "chess")
    private val skip = setOf("the", "and", "you", "for", "can", "please", "jarvis", "what", "with", "that", "this", "when", "who", "get", "set", "turn", "how")

    fun pick(all: JSONArray, said: String): JSONArray {
        val words = said.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length > 2 }
        val wanted = (words.filter { it !in skip } + words.mapNotNull { synonyms[it] }).map { it.removeSuffix("s") }.toSet()
        val scored = (0 until all.length()).map { i ->
            val t = all.getJSONObject(i)
            val f = t.getJSONObject("function")
            val name = f.getString("name").split("_").map { it.removeSuffix("s") }
            val desc = f.optString("description").lowercase().split(Regex("[^a-z0-9]+")).map { it.removeSuffix("s") }.toSet()
            val score = wanted.sumOf { w -> (if (w in name) 5 else 0) + (if (w in desc) 1 else 0) as Int }
            Triple(t, f.getString("name"), score)
        }
        if (scored.none { it.third > 0 }) return all // unclear request: send everything
        val out = JSONArray()
        scored.filter { it.second in always }.forEach { out.put(it.first) }
        scored.filter { it.second !in always && it.third > 0 }.sortedByDescending { it.third }.take(18).forEach { out.put(it.first) }
        return out
    }
}

private fun prefs(ctx: Context) = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE)
private fun list(ctx: Context, key: String) = try { JSONArray(prefs(ctx).getString(key, "[]")) } catch (e: Exception) { JSONArray() }

internal fun alert(ctx: Context, title: String, text: String) {
    val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    nm.createNotificationChannel(NotificationChannel("jarvis_remind", "Jarvis reminders", NotificationManager.IMPORTANCE_HIGH))
    nm.notify((System.currentTimeMillis() % 100000).toInt(), Notification.Builder(ctx, "jarvis_remind")
        .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle(title).setContentText(text)
        .setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true).build())
}

object People {
    fun remember(ctx: Context, name: String, details: String): String {
        if (name.isBlank()) return "What is their name?"
        val day = java.text.SimpleDateFormat("d MMMM", java.util.Locale.ENGLISH).format(java.util.Date())
        val a = list(ctx, "people").put(JSONObject().put("name", name.trim()).put("details", details.trim()).put("day", day))
        prefs(ctx).edit().putString("people", a.toString()).apply()
        return "I will remember ${name.trim()}."
    }

    fun find(ctx: Context, query: String): String {
        val a = list(ctx, "people")
        val words = query.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length > 2 }
        val hits = (0 until a.length()).map { a.getJSONObject(it) }.filter { p ->
            val all = (p.optString("name") + " " + p.optString("details")).lowercase()
            words.isEmpty() || words.any { all.contains(it) }
        }
        if (hits.isEmpty()) return "I have nobody saved that matches."
        return hits.takeLast(8).joinToString(" ") { "${it.optString("name")}, met ${it.optString("day")}: ${it.optString("details")}." }
    }
}

object Later {
    /** Schedules a text for the next time the clock shows hour:minute. */
    fun text(ctx: Context, name: String, number: String, message: String, hour: Int, minute: Int): String {
        val c = Calendar.getInstance()
        c.set(Calendar.HOUR_OF_DAY, hour); c.set(Calendar.MINUTE, minute); c.set(Calendar.SECOND, 0)
        if (c.timeInMillis <= System.currentTimeMillis()) c.add(Calendar.DAY_OF_YEAR, 1)
        val i = Intent(ctx, LaterReceiver::class.java).setData(Uri.parse("jarvis://later/" + System.currentTimeMillis()))
            .putExtra("number", number).putExtra("name", name).putExtra("message", message)
        val pi = PendingIntent.getBroadcast(ctx, 0, i, PendingIntent.FLAG_IMMUTABLE)
        ctx.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, c.timeInMillis, pi)
        return "I will text $name at " + String.format("%02d:%02d", hour, minute) + "."
    }

    fun savePlace(ctx: Context, place: String, here: Location?): String {
        if (place.isBlank()) return "What should I call this place?"
        if (here == null) return "I could not find your location. Switch location on and try again."
        val p = try { JSONObject(prefs(ctx).getString("places", "{}")!!) } catch (e: Exception) { JSONObject() }
        p.put(place.trim().lowercase(), JSONObject().put("lat", here.latitude).put("lon", here.longitude))
        prefs(ctx).edit().putString("places", p.toString()).apply()
        return "Saved this spot as ${place.trim()}."
    }

    fun remindAt(ctx: Context, place: String, text: String): String {
        val p = try { JSONObject(prefs(ctx).getString("places", "{}")!!) } catch (e: Exception) { JSONObject() }
        val at = p.optJSONObject(place.trim().lowercase())
            ?: return "I do not know where $place is. When you are there, say: save this place as $place."
        if (ctx.checkSelfPermission(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            ctx.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "Set location for Jarvis to Allow all the time, then ask me again."
        }
        return try {
            val i = Intent(ctx, PlaceReceiver::class.java).setData(Uri.parse("jarvis://place/" + System.currentTimeMillis()))
                .putExtra("place", place).putExtra("text", text)
            val pi = PendingIntent.getBroadcast(ctx, 0, i, PendingIntent.FLAG_MUTABLE)
            ctx.getSystemService(LocationManager::class.java).addProximityAlert(at.getDouble("lat"), at.getDouble("lon"), 150f, -1L, pi)
            "I will remind you to $text when you get to $place."
        } catch (e: Exception) {
            "I could not set that location reminder."
        }
    }
}

class LaterReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val number = intent.getStringExtra("number") ?: return
        val name = intent.getStringExtra("name") ?: number
        val message = intent.getStringExtra("message") ?: return
        try {
            @Suppress("DEPRECATION")
            val sms = if (android.os.Build.VERSION.SDK_INT >= 31) ctx.getSystemService(SmsManager::class.java) else SmsManager.getDefault()
            sms.sendMultipartTextMessage(number, null, sms.divideMessage(message), null, null)
            alert(ctx, "Text sent to $name", message)
        } catch (e: Exception) {
            alert(ctx, "Text to $name failed", message)
        }
    }
}

class PlaceReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (!intent.getBooleanExtra(LocationManager.KEY_PROXIMITY_ENTERING, false)) return
        alert(ctx, "You are at " + intent.getStringExtra("place"), intent.getStringExtra("text") ?: "")
        val pi = PendingIntent.getBroadcast(ctx, 0, Intent(ctx, PlaceReceiver::class.java).setData(intent.data), PendingIntent.FLAG_MUTABLE)
        ctx.getSystemService(LocationManager::class.java).removeProximityAlert(pi) // remind once
    }
}
