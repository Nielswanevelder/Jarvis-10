package com.niel.jarvis

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import org.json.JSONArray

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
