package com.omega.party

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

object Notifications {
    const val CH_SERVICE = "party_service"
    const val CH_EVENTS = "party_events"
    const val ID_SERVICE = 1
    private const val ID_EPISODE = 2
    private const val ID_CHAT = 3
    private const val ID_SHARE = 4
    private const val ID_YT = 5

    /** Uygulama ekranı önde mi (önde ise sohbet bildirimi gösterilmez). */
    @Volatile var appVisible = false

    private var lastEpisodeNotice = ""
    private var lastEpisodeAt = 0L

    fun ensureChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_SERVICE, "Oda bağlantısı", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_EVENTS, "Sohbet ve bölüm", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Karşının izlediği uygulamayı açar (bizde kurulu değilse Party'yi). */
    private fun openPlayer(ctx: Context, pkg: String?): PendingIntent {
        val i = pkg?.takeIf { it.isNotEmpty() }?.let { ctx.packageManager.getLaunchIntentForPackage(it) }
            ?: Intent(ctx, MainActivity::class.java)
        return PendingIntent.getActivity(ctx, 1, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun service(ctx: Context, text: String): Notification {
        val leave = PendingIntent.getService(
            ctx, 2, Intent(ctx, PartyService::class.java).setAction(PartyService.ACTION_LEAVE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(ctx, CH_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_party)
            .setContentTitle("Party · Oda ${PartyState.room ?: ""}")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openApp(ctx))
            .addAction(Notification.Action.Builder(null, "Ayrıl", leave).build())
            .build()
    }

    fun episode(ctx: Context, who: String, label: String, pkg: String?) {
        val key = "$who|$label"
        val now = System.currentTimeMillis()
        if (key == lastEpisodeNotice && now - lastEpisodeAt < 60_000) return
        lastEpisodeNotice = key; lastEpisodeAt = now
        notify(ctx, ID_EPISODE, Notification.Builder(ctx, CH_EVENTS)
            .setSmallIcon(R.drawable.ic_stat_party)
            .setContentTitle("$who başka içeriğe geçti")
            .setContentText("$label — sen de geç")
            .setAutoCancel(true)
            .setContentIntent(openPlayer(ctx, pkg ?: PartyState.appPkg))
            .build())
    }

    fun chat(ctx: Context, who: String, text: String) {
        if (appVisible) return
        notify(ctx, ID_CHAT, Notification.Builder(ctx, CH_EVENTS)
            .setSmallIcon(R.drawable.ic_stat_party)
            .setContentTitle(who)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openApp(ctx))
            .build())
    }

    /** Senkron desteklemeyen uygulama için kısa uyarı (TV+). */
    fun noSyncNote(p: Platform) = if (p.noSync) " — senkron yok, 1-2-3 ile başlatın" else ""

    fun shared(ctx: Context, who: String, title: String, episode: String?, url: String) {
        val open = PendingIntent.getActivity(ctx, 3, Platforms.openIntent(ctx, url),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        notify(ctx, ID_SHARE, Notification.Builder(ctx, CH_EVENTS)
            .setSmallIcon(R.drawable.ic_stat_party)
            .setContentTitle("$who bunu açtı: $title")
            .setContentText(episode?.let { "$it · dokun, aç" } ?: ("Dokun, aç" + (Platforms.byUrl(url)?.let { " (${it.name})" + noSyncNote(it) } ?: "")))
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Aç", open).build())
            .build())
    }

    /** "X YouTube'da bir video açtı" + Katıl: izleme sayfası Chrome'da açılır. */
    fun youtube(ctx: Context, who: String, title: String, room: String) {
        val open = PendingIntent.getActivity(ctx, 4, YouTube.playerIntent(ctx, room),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        notify(ctx, ID_YT, Notification.Builder(ctx, CH_EVENTS)
            .setSmallIcon(R.drawable.ic_stat_party)
            .setContentTitle("$who YouTube'da video açtı")
            .setContentText("$title · Katıl'a dokun, birlikte izleyin")
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Katıl", open).build())
            .build())
    }

    fun cancelYoutube(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).cancel(ID_YT)

    fun cancelChat(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).cancel(ID_CHAT)

    private fun notify(ctx: Context, id: Int, n: Notification) {
        try { ctx.getSystemService(NotificationManager::class.java).notify(id, n) } catch (_: SecurityException) {}
    }
}
