package com.niel.jarvis

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.util.Base64
import android.widget.EditText
import android.widget.LinearLayout
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Jarvis's own phone line: a Twilio number that rings the user and speaks a message. */
object Calls {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("jarvis_line", Context.MODE_PRIVATE)
    private val fields = listOf("sid" to "Twilio Account SID", "token" to "Twilio Auth Token",
        "from" to "Jarvis's number, like +1555...", "to" to "Your number, like +27...")

    fun setup(ctx: Context) {
        val box = LinearLayout(ctx)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(40, 10, 40, 0)
        val inputs = fields.map { (key, hint) ->
            val e = EditText(ctx)
            e.hint = hint
            e.inputType = if (key == "token") InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
            e.setText(prefs(ctx).getString(key, ""))
            box.addView(e)
            key to e
        }
        AlertDialog.Builder(ctx).setTitle("Jarvis's phone line").setView(box)
            .setPositiveButton("Save") { _, _ ->
                val edit = prefs(ctx).edit()
                inputs.forEach { (k, e) -> edit.putString(k, e.text.toString().trim()) }
                edit.apply()
            }
            .setNegativeButton("Cancel", null).show()
    }

    /** Only ever rings the user's own saved number. Must be called off the main thread. */
    fun callMe(ctx: Context, message: String): String {
        val v = fields.map { prefs(ctx).getString(it.first, "") ?: "" }
        if (v.any { it.isEmpty() }) return "My phone line is not set up yet. Tap the Jarvis phone line button."
        val (sid, token, from, to) = v
        val said = message.ifBlank { "This is Jarvis calling you." }
            .replace("&", "and").replace("<", "").replace(">", "")
        val twiml = "<Response><Pause length=\"1\"/><Say voice=\"Polly.Brian\">$said</Say></Response>"
        fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        return try {
            val c = URL("https://api.twilio.com/2010-04-01/Accounts/$sid/Calls.json").openConnection() as HttpURLConnection
            c.requestMethod = "POST"
            c.doOutput = true
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.setRequestProperty("Authorization", "Basic " + Base64.encodeToString("$sid:$token".toByteArray(), Base64.NO_WRAP))
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.outputStream.use { it.write("To=${enc(to)}&From=${enc(from)}&Twiml=${enc(twiml)}".toByteArray()) }
            if (c.responseCode < 300) "Calling you now."
            else "The call failed: " + (c.errorStream?.bufferedReader()?.readText()?.take(200) ?: c.responseCode.toString())
        } catch (e: Exception) {
            "I could not place the call."
        }
    }
}
