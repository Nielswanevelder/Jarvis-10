package com.niel.jarvis

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.Settings
import java.util.Locale

/** Small phone helpers: flashlight, find my phone, Do Not Disturb, battery and storage, next alarm. */
object PhoneTools {
    private val ui = Handler(Looper.getMainLooper())
    private var torchOn = false
    private var ringtone: android.media.Ringtone? = null
    private var savedAlarmVol = -1

    fun torch(ctx: Context, on: Boolean): String {
        return try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
                ?: return "This phone has no flashlight."
            cm.setTorchMode(id, on)
            torchOn = on
            if (on) "Torch on." else "Torch off."
        } catch (e: Exception) {
            "I could not use the flashlight right now."
        }
    }

    fun torchIsOn() = torchOn

    /** Plays the alarm sound at full volume for 30 seconds, even if the phone is on silent. */
    fun findPhone(ctx: Context): String {
        return try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            savedAlarmVol = am.getStreamVolume(AudioManager.STREAM_ALARM)
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val r = RingtoneManager.getRingtone(ctx, uri)
            r.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            ringtone?.stop()
            ringtone = r
            r.play()
            ui.postDelayed({ stopFinding(ctx) }, 30000L)
            "Ringing your phone loudly for thirty seconds. Say stop ringing to end it."
        } catch (e: Exception) {
            "I could not ring the phone."
        }
    }

    fun stopFinding(ctx: Context): String {
        try {
            ringtone?.stop()
            ringtone = null
            if (savedAlarmVol >= 0) {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVol, 0)
                savedAlarmVol = -1
            }
        } catch (e: Exception) {
        }
        return "Stopped ringing."
    }

    /** Turns Do Not Disturb on for the given number of minutes (0 = until turned off), or off. */
    fun doNotDisturb(ctx: Context, on: Boolean, minutes: Int): String {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) {
            try {
                ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {
            }
            return "I need Do Not Disturb access first. I have opened the settings. Switch Jarvis on there, then ask me again."
        }
        return try {
            if (on) {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE)
                if (minutes > 0) {
                    ui.postDelayed({
                        try { nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL) } catch (e: Exception) { }
                    }, minutes * 60_000L)
                    "Do Not Disturb is on for $minutes minutes."
                } else {
                    "Do Not Disturb is on. Tell me when to turn it off."
                }
            } else {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                "Do Not Disturb is off."
            }
        } catch (e: Exception) {
            "I could not change Do Not Disturb."
        }
    }

    fun batteryAndStorage(ctx: Context): String {
        val sb = StringBuilder()
        val bi = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (bi != null) {
            val level = bi.getIntExtra("level", -1)
            val scale = bi.getIntExtra("scale", 100)
            val status = bi.getIntExtra("status", -1)
            val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val charging = status == 2 || status == 5
            if (pct >= 0) sb.append("Battery is at $pct percent").append(if (charging) " and charging. " else ". ")
        }
        try {
            val st = StatFs(Environment.getDataDirectory().path)
            val freeGb = st.availableBytes / 1_000_000_000.0
            val totalGb = st.totalBytes / 1_000_000_000.0
            sb.append(String.format(Locale.US, "Storage: %.0f gigabytes free of %.0f.", freeGb, totalGb))
        } catch (e: Exception) {
        }
        return sb.toString().trim().ifEmpty { "I could not read the battery." }
    }

    fun nextAlarm(ctx: Context): String {
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val info = am.nextAlarmClock ?: return "You have no alarm set."
        val mins = ((info.triggerTime - System.currentTimeMillis()) / 60000L).coerceAtLeast(0L)
        val h = mins / 60
        val m = mins % 60
        val at = java.text.SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date(info.triggerTime))
        val left = when {
            h > 0 && m > 0 -> "$h hours and $m minutes"
            h > 0 -> "$h hours"
            else -> "$m minutes"
        }
        return "Your next alarm is at $at, in $left."
    }

    /** stream: media, ring, alarm or call. action: up, down, mute, unmute, or use percent (0-100). */
    fun volume(ctx: Context, stream: String, action: String, percent: Int): String {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val w = stream.lowercase()
        val id = when {
            w.contains("ring") || w.contains("notif") -> AudioManager.STREAM_RING
            w.contains("alarm") -> AudioManager.STREAM_ALARM
            w.contains("call") -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
        val name = when (id) {
            AudioManager.STREAM_RING -> "Ring"
            AudioManager.STREAM_ALARM -> "Alarm"
            AudioManager.STREAM_VOICE_CALL -> "Call"
            else -> "Media"
        }
        return try {
            val a = action.lowercase()
            val max = am.getStreamMaxVolume(id)
            val step = (max / 5).coerceAtLeast(1)
            val now = am.getStreamVolume(id)
            when {
                percent in 0..100 -> am.setStreamVolume(id, Math.round(max * percent / 100f), AudioManager.FLAG_SHOW_UI)
                a.contains("unmute") -> am.adjustStreamVolume(id, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                a.contains("mute") -> am.adjustStreamVolume(id, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                a.contains("down") || a.contains("lower") -> am.setStreamVolume(id, (now - step).coerceAtLeast(0), AudioManager.FLAG_SHOW_UI)
                a.contains("max") || a.contains("full") -> am.setStreamVolume(id, max, AudioManager.FLAG_SHOW_UI)
                else -> am.setStreamVolume(id, (now + step).coerceAtMost(max), AudioManager.FLAG_SHOW_UI)
            }
            "$name volume is at ${am.getStreamVolume(id) * 100 / max} percent."
        } catch (e: Exception) {
            "I could not change that volume. It may need Do Not Disturb access."
        }
    }

    /** action: play, pause, next or previous, sent to whatever player is active. */
    fun media(ctx: Context, action: String): String {
        val a = action.lowercase()
        val (code, said) = when {
            a.contains("next") || a.contains("skip") -> android.view.KeyEvent.KEYCODE_MEDIA_NEXT to "Next track."
            a.contains("prev") || a.contains("back") -> android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS to "Previous track."
            a.contains("pause") || a.contains("stop") -> android.view.KeyEvent.KEYCODE_MEDIA_PAUSE to "Paused."
            else -> android.view.KeyEvent.KEYCODE_MEDIA_PLAY to "Playing."
        }
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
        return said
    }

    fun brightness(ctx: Context, action: String, percent: Int): String {
        if (!Settings.System.canWrite(ctx)) {
            open(ctx, Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName)))
            return "I need permission to change system settings. Switch it on for Jarvis, then ask me again."
        }
        return try {
            val cr = ctx.contentResolver
            val now = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128)
            val a = action.lowercase()
            val value = when {
                percent in 0..100 -> 255 * percent / 100
                a.contains("down") || a.contains("lower") || a.contains("dim") -> now - 51
                a.contains("max") || a.contains("full") -> 255
                else -> now + 51
            }.coerceIn(10, 255)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, value)
            "Brightness is at ${value * 100 / 255} percent."
        } catch (e: Exception) {
            "I could not change the brightness."
        }
    }

    /** action: lock or screenshot. Uses the accessibility service (Android 9 and newer). */
    fun screenAction(action: String): String {
        if (android.os.Build.VERSION.SDK_INT < 28) return "This Android version does not allow that."
        val s = JarvisAccessibility.instance
            ?: return "Switch Jarvis on under Accessibility in your phone settings first."
        return if (action.lowercase().contains("shot")) {
            // wait a moment so the spoken reply does not get in the way
            ui.postDelayed({ s.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT) }, 800L)
            "Taking a screenshot."
        } else {
            if (s.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)) "Phone locked."
            else "I could not lock the phone."
        }
    }

    fun connectionPanel(ctx: Context, which: String): String {
        val bt = which.lowercase().contains("blue")
        val intent = if (bt) Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        else if (android.os.Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_WIFI)
        else Intent(Settings.ACTION_WIFI_SETTINGS)
        val label = if (bt) "Bluetooth" else "Wi-Fi"
        return if (open(ctx, intent)) "I have opened the $label controls for you." else "I could not open the $label controls."
    }

    private fun open(ctx: Context, intent: Intent): Boolean = try {
        ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: Exception) {
        false
    }
}
