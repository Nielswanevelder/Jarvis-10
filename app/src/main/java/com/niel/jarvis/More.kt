package com.niel.jarvis

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.speech.RecognizerIntent
import android.widget.RemoteViews

/** English or Afrikaans for listening, speaking and answering. */
object Lang {
    @Volatile var af = false

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("jarvis", Context.MODE_PRIVATE)

    fun load(ctx: Context) { af = prefs(ctx).getBoolean("afrikaans", false) }

    fun set(ctx: Context, language: String): String {
        val wantAf = language.lowercase().startsWith("af")
        prefs(ctx).edit().putBoolean("afrikaans", wantAf).apply()
        af = wantAf
        return if (wantAf) "Goed, ek praat nou Afrikaans." else "Very well, English it is."
    }

    fun listen(ctx: Context, i: Intent) {
        load(ctx)
        if (af) i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "af-ZA")
    }

    fun prompt(ctx: Context): String {
        load(ctx)
        return if (af) " Always answer in Afrikaans." else ""
    }
}

/** Home screen button: one tap and Jarvis listens. */
class TalkWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, manager: AppWidgetManager, ids: IntArray) {
        val open = Intent(ctx, MainActivity::class.java).setAction("com.niel.jarvis.TALK")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(ctx, 3, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val views = RemoteViews(ctx.packageName, ctx.resources.getIdentifier("widget", "layout", ctx.packageName))
        views.setOnClickPendingIntent(ctx.resources.getIdentifier("widget_button", "id", ctx.packageName), pi)
        manager.updateAppWidget(ids, views)
    }
}
