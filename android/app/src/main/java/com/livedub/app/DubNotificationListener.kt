package com.livedub.app

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.provider.Settings
import android.service.notification.NotificationListenerService

/**
 * Enables MediaSessionManager.getActiveSessions() so BubbleDubService can read
 * playback position, play/pause state, and speed from YouTube / Morphe YouTube.
 */
class DubNotificationListener : NotificationListenerService() {

    companion object {
        fun isNotificationAccessEnabled(context: Context): Boolean {
            val flat = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val component = ComponentName(context, DubNotificationListener::class.java)
            return flat.contains(component.flattenToString()) ||
                flat.contains(component.flattenToShortString())
        }

        fun getYouTubeController(context: Context): MediaController? {
            if (!isNotificationAccessEnabled(context)) return null
            return try {
                val mgr = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                val component = ComponentName(context, DubNotificationListener::class.java)
                val sessions = mgr.getActiveSessions(component)
                sessions.firstOrNull { ctrl ->
                    val pkg = ctrl.packageName.lowercase()
                    pkg.contains("youtube") || pkg.contains("morphe") || pkg.contains("revanced")
                } ?: sessions.firstOrNull { it.packageName != context.packageName }
            } catch (_: Exception) {
                null
            }
        }
    }
}
