package com.omega.party

import android.service.notification.NotificationListenerService

/**
 * Boş bildirim dinleyicisi. Tek amacı: Android, başka uygulamaların medya oturumlarını
 * (MediaSessionManager.getActiveSessions) yalnızca bildirim erişimi verilmiş uygulamalara açıyor.
 * Bildirimlerin içeriği okunmaz.
 */
class PartyListener : NotificationListenerService()
