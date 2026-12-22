package com.omega.party

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import org.json.JSONArray
import org.json.JSONObject

/**
 * Odada olunduğu sürece çalışan ön plan servisi: röle bağlantısı + Netflix senkronu.
 * Uygulama ekranı kapalıyken (Netflix öndeyken) senkron bununla sürer.
 */
class PartyService : Service() {

    private var client: SyncClient? = null
    private var engine: SyncEngine? = null
    private var lastNoticeText = ""
    private var bubble: BubbleOverlay? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Notifications.ensureChannels(this)
        current = this
        bubble = BubbleOverlay(this, ::sendChat)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_LEAVE -> { leave(); return START_NOT_STICKY }
            ACTION_JOIN -> {
                val room = intent.getStringExtra(EXTRA_ROOM) ?: return START_NOT_STICKY
                val name = intent.getStringExtra(EXTRA_NAME) ?: "?"
                goForeground("Bağlanıyor…")
                join(room, name)
            }
        }
        return START_NOT_STICKY
    }

    private fun goForeground(text: String) {
        val n = Notifications.service(this, text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifications.ID_SERVICE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(Notifications.ID_SERVICE, n)
        }
    }

    private fun join(room: String, name: String) {
        if (PartyState.room == room && client != null) return
        stopSession()
        PartyState.room = room
        PartyState.myName = name
        getSharedPreferences("party", MODE_PRIVATE).edit().putString("lastRoom", room).apply()
        PartyState.chat.clear()
        val e = SyncEngine(this)
        val c = SyncClient(room, PartyState.myId, name, ::onMessage)
        e.client = c
        engine = e; client = c
        PartyState.addListener(stateListener)
        e.start()
        c.start()
    }

    private fun onMessage(m: JSONObject) {
        when (m.optString("type")) {
            "joined" -> {
                PartyState.conn = Conn.CONNECTED
                PartyState.wasConnected = true
                PartyState.hostId = PartyState.person(m.optString("host"))
                PartyState.peers = peers(m.optJSONArray("peers"))
                PartyState.yt = ytVideo(m.optJSONObject("yt"))
                PartyState.changed()
            }
            "peer_join" -> {
                PartyState.hostId = PartyState.person(m.optString("host"))
                PartyState.peers = peers(m.optJSONArray("peers"))
                PartyState.syncLabel = "${m.optString("name")} katıldı"
                PartyState.changed()
                // yeni gelen hemen aynı yere gelsin
                android.os.Handler(mainLooper).postDelayed({ engine?.sendSyncNow() }, 1200)
            }
            "peer_leave" -> {
                PartyState.hostId = PartyState.person(m.optString("host"))
                PartyState.peers = peers(m.optJSONArray("peers"))
                PartyState.syncLabel = "${m.optString("name")} ayrıldı"
                PartyState.changed()
            }
            "error" -> {
                PartyState.syncLabel = when (m.optString("reason")) {
                    "room_full" -> "Oda dolu"
                    "busy" -> "Sunucu meşgul"
                    "bad_video" -> "Bu bir YouTube video bağlantısı değil"
                    else -> "Sunucu hatası: ${m.optString("reason")}"
                }
                PartyState.changed()
            }
            "chat" -> {
                val text = m.optString("text").take(500)
                if (text.isBlank()) return
                val who = m.optString("name", "?")
                // kendi tarayıcı sayfamızdan yazdıklarımız: bizim mesajımız, bildirim yok
                if (PartyState.person(m.optString("from")) == PartyState.myId) {
                    PartyState.addChat(ChatLine("Sen", text, mine = true)); return
                }
                PartyState.addChat(ChatLine(who, text, mine = false))
                // baloncuk görünüyorsa önizlemeyi o gösterir; sistem bildirimi gereksiz
                if (bubble?.showing != true) Notifications.chat(this, who, text)
            }
            "wt_open" -> {
                val url = m.optString("url")
                if (!NetflixController.isNetflixUrl(url)) return
                val who = m.optString("name", "?")
                val title = m.optString("title").take(120).ifBlank { "Netflix" }
                val ep = m.optString("ep").take(80).ifBlank { null }
                PartyState.shared = SharedTitle(who, title, url, ep)
                PartyState.addChat(ChatLine(who, "📺 $title paylaştı" + (ep?.let { " · $it" } ?: ""), mine = false))
                Notifications.shared(this, who, title, ep, url)
            }
            "yt_open" -> {
                val v = ytVideo(m.optJSONObject("yt")) ?: return
                PartyState.yt = v
                val mine = PartyState.person(m.optString("from")) == PartyState.myId
                val title = v.title ?: "YouTube videosu"
                PartyState.addChat(ChatLine(if (mine) "Sen" else v.ownerName, "▶ YouTube: $title", mine = mine))
                if (!mine) Notifications.youtube(this, v.ownerName, title, PartyState.room ?: return)
            }
            "yt_state" -> {
                val v = ytVideo(m.optJSONObject("yt")) ?: return
                val before = PartyState.yt
                PartyState.yt = v
                if (m.optBoolean("ownerChanged") && before?.ownerId != v.ownerId) {
                    PartyState.syncLabel = if (v.ownerId == PartyState.myId) "YouTube kontrolü sende" else "YouTube kontrolü ${v.ownerName}'de"
                }
                PartyState.changed()
            }
            "yt_close" -> {
                PartyState.yt = null
                Notifications.cancelYoutube(this)
                PartyState.changed()
            }
            else -> engine?.onRemote(m)
        }
    }

    fun sendChat(text: String) {
        val t = text.trim().take(500)
        if (t.isEmpty()) return
        val ok = client?.send(JSONObject().put("type", "chat").put("text", t)) ?: false
        PartyState.addChat(ChatLine(if (ok) "Sen" else "Sen (gitmedi)", t, mine = true))
    }

    /** YouTube videosunu odada açar; herkese "Katıl" bildirimi gider, kontrol bizde olur. */
    fun sendYoutube(videoId: String): Boolean =
        client?.send(JSONObject().put("type", "yt_open").put("videoId", videoId)) ?: false

    private fun ytVideo(o: JSONObject?): YtVideo? {
        if (o == null) return null
        val id = o.optString("videoId").takeIf { it.isNotEmpty() } ?: return null
        return YtVideo(id, o.optString("title").take(120).ifBlank { null }, o.optString("owner"), o.optString("ownerName", "?"))
    }

    /** Netflix'ten Party'ye paylaşılan bağlantıyı odaya gönderir (ShareActivity çağırır). */
    fun sendShare(title: String, url: String): Boolean {
        val ep = engine?.netflix?.episode()?.label
        val m = JSONObject().put("type", "wt_open").put("url", url).put("title", title)
        if (ep != null) m.put("ep", ep)
        val ok = client?.send(m) ?: false
        if (ok) PartyState.addChat(ChatLine("Sen", "📺 $title paylaştın", mine = true))
        return ok
    }

    private fun peers(a: JSONArray?): List<Peer> {
        if (a == null) return emptyList()
        // aynı kişinin uygulaması ve tarayıcı sayfası tek kişi sayılır
        return (0 until a.length()).map { a.getJSONObject(it) }
            .map { Peer(PartyState.person(it.optString("id")), it.optString("name")) }
            .distinctBy { it.id }
    }

    private val stateListener: () -> Unit = {
        bubble?.update(PartyState.room != null && bubbleEnabled(this) && !Notifications.appVisible)
        val text = buildString {
            append(PartyState.connLabel())
            if (PartyState.netflixFound && PartyState.conn == Conn.CONNECTED) append(" · ${PartyState.netflixLabel.substringBefore(" ·")}")
        }
        if (text != lastNoticeText) {
            lastNoticeText = text
            try {
                getSystemService(android.app.NotificationManager::class.java)
                    .notify(Notifications.ID_SERVICE, Notifications.service(this, text))
            } catch (_: SecurityException) {}
        }
    }

    private fun stopSession() {
        PartyState.removeListener(stateListener)
        bubble?.removeAll()
        client?.stop(); client = null
        engine?.stop(); engine = null
    }

    private fun leave() {
        stopSession()
        PartyState.reset()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        stopSession()
        if (current === this) current = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_JOIN = "com.omega.party.JOIN"
        const val ACTION_LEAVE = "com.omega.party.LEAVE"
        const val EXTRA_ROOM = "room"
        const val EXTRA_NAME = "name"

        @Volatile var current: PartyService? = null

        fun bubbleEnabled(ctx: Context) =
            ctx.getSharedPreferences("party", Context.MODE_PRIVATE).getBoolean("bubble", true)

        fun join(ctx: Context, room: String, name: String) {
            ctx.startForegroundService(Intent(ctx, PartyService::class.java)
                .setAction(ACTION_JOIN).putExtra(EXTRA_ROOM, room).putExtra(EXTRA_NAME, name))
        }

        fun leave(ctx: Context) {
            ctx.startService(Intent(ctx, PartyService::class.java).setAction(ACTION_LEAVE))
        }
    }
}
