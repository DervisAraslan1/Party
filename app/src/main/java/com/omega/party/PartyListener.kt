package com.omega.party

import android.app.Notification
import android.media.session.MediaSession
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Bildirim dinleyicisi. Asıl amacı: Android, başka uygulamaların medya oturumlarını
 * (MediaSessionManager.getActiveSessions) yalnızca bildirim erişimi verilmiş uygulamalara açıyor.
 * Ek olarak: bazı uygulamalar oturumu "etkin" yapmadan yalnız bildirime iliştiriyor; o jetonlar
 * buradan okunur ([mediaTokens]). Bildirim içeriği saklanmaz, yalnız tanı ekranında gösterilir.
 */
class PartyListener : NotificationListenerService() {

    override fun onListenerConnected() { instance = this }
    override fun onListenerDisconnected() { if (instance === this) instance = null }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }

    companion object {
        @Volatile var instance: PartyListener? = null
            private set

        fun notifications(): List<StatusBarNotification> =
            try { instance?.activeNotifications?.toList() ?: emptyList() } catch (_: Throwable) { emptyList() }

        /** Bildirimlere iliştirilmiş medya oturumu jetonları (paket → jeton). */
        fun mediaTokens(): List<Pair<String, MediaSession.Token>> = notifications().mapNotNull { sbn ->
            @Suppress("DEPRECATION")
            val t = sbn.notification.extras?.getParcelable(Notification.EXTRA_MEDIA_SESSION) as? MediaSession.Token
            t?.let { sbn.packageName to it }
        }
    }
}
