package com.niel.jarvis

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class NotifService : NotificationListenerService() {
    companion object {
        var instance: NotifService? = null
        var listener: ((StatusBarNotification) -> Unit)? = null
    }

    override fun onListenerConnected() {
        instance = this
    }

    override fun onListenerDisconnected() {
        instance = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        listener?.invoke(sbn)
    }

    fun markRead(sbn: StatusBarNotification) {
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
}
