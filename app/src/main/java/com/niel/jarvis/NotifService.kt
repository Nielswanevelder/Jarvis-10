package com.niel.jarvis

import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class NotifService : NotificationListenerService() {
    companion object {
        var instance: NotifService? = null
        var listener: ((StatusBarNotification) -> Unit)? = null
        var driveListener: ((StatusBarNotification) -> Unit)? = null
        var lastReplyable: StatusBarNotification? = null
    }

    override fun onListenerConnected() {
        instance = this
    }

    override fun onListenerDisconnected() {
        instance = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        listener?.invoke(sbn)
        driveListener?.invoke(sbn)
        try { AutoReply.onNotification(applicationContext, sbn) } catch (e: Exception) { }
        try { RuleQueue.onNotification(applicationContext, sbn) } catch (e: Exception) { }
    }

    private val clearedByJarvis = java.util.Collections.synchronizedSet(HashSet<String>())

    override fun onNotificationRemoved(sbn: StatusBarNotification, rankingMap: RankingMap?, reason: Int) {
        if (clearedByJarvis.remove(sbn.key)) return
        // only you (tap or swipe) or WhatsApp itself (you read or answered it) count as handled
        if (reason != REASON_CLICK && reason != REASON_CANCEL && reason != REASON_CANCEL_ALL && reason != REASON_APP_CANCEL) return
        try { AutoReply.onNotificationRemoved(applicationContext, sbn) } catch (e: Exception) { }
    }

    fun markRead(sbn: StatusBarNotification) {
        clearedByJarvis.add(sbn.key)
        val acts0 = sbn.notification.actions
        if (acts0 != null && acts0.any { it.remoteInputs != null && it.remoteInputs.isNotEmpty() }) {
            lastReplyable = sbn
        }
        try {
            val acts = sbn.notification.actions
            if (acts != null) {
                for (a in acts) {
                    if (a.title?.toString()?.lowercase()?.contains("mark as read") == true) {
                        a.actionIntent?.send()
                        break
                    }
                }
            }
        } catch (e: Exception) {
        }
        try {
            cancelNotification(sbn.key)
        } catch (e: Exception) {
        }
    }

    fun replyTo(sbn: StatusBarNotification, msg: String): Boolean {
        val acts = sbn.notification.actions ?: return false
        for (a in acts) {
            val ris = a.remoteInputs
            if (ris == null || ris.isEmpty()) continue
            val intent = Intent()
            val bundle = Bundle()
            for (ri in ris) bundle.putCharSequence(ri.resultKey, msg)
            RemoteInput.addResultsToIntent(ris, intent, bundle)
            return try {
                a.actionIntent.send(this, 0, intent)
                true
            } catch (e: Exception) {
                false
            }
        }
        return false
    }
}
