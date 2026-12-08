package com.omega.party

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings

/**
 * B yolu denemesi: resmi Netflix uygulamasının medya oturumunu okuyup komut göndermek.
 * Yalnızca oynatma durumu/konumu/başlık okunur; video akışına dokunulmaz.
 */
class NetflixAppProbe(private val ctx: Context, private val log: (String) -> Unit) {

    private val msm = ctx.getSystemService(MediaSessionManager::class.java)
    private val listener = ComponentName(ctx, PartyListener::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var controller: MediaController? = null
    private var started = false

    fun hasAccess(): Boolean {
        val enabled = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: ""
        return enabled.contains(ctx.packageName)
    }

    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        attach(list ?: emptyList())
    }

    fun start() {
        if (started) return
        try {
            msm.addOnActiveSessionsChangedListener(sessionsChanged, listener, main)
            started = true
            val list = msm.getActiveSessions(listener)
            log("Medya oturumları: " + list.joinToString { it.packageName }.ifEmpty { "yok" })
            attach(list)
        } catch (t: Throwable) {
            log("Medya oturumu okunamadı: ${t.javaClass.simpleName} ${t.message ?: ""}")
        }
    }

    fun stop() {
        try { msm.removeOnActiveSessionsChangedListener(sessionsChanged) } catch (_: Throwable) {}
        controller?.unregisterCallback(callback)
        controller = null
        started = false
    }

    private fun attach(list: List<MediaController>) {
        val nf = list.firstOrNull { it.packageName == NETFLIX_PKG }
        if (nf == null) {
            if (controller != null) log("Netflix medya oturumu kapandı")
            controller?.unregisterCallback(callback)
            controller = null
            return
        }
        if (controller?.sessionToken == nf.sessionToken) return
        controller?.unregisterCallback(callback)
        controller = nf
        nf.registerCallback(callback, main)
        log("Netflix medya oturumu BULUNDU")
        describe(nf.playbackState)
        describeMeta(nf.metadata)
    }

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = describe(state)
        override fun onMetadataChanged(metadata: MediaMetadata?) = describeMeta(metadata)
        override fun onSessionDestroyed() {
            log("Netflix oturumu yok edildi"); controller = null
        }
    }

    private var lastStateKey = ""

    private fun describe(s: PlaybackState?) {
        if (s == null) { log("Durum: yok"); return }
        val key = "${s.state}|${s.actions}"
        val pos = currentPosition() ?: s.position
        if (key == lastStateKey) {
            log("Konum güncellendi: ${fmt(pos)}"); return
        }
        lastStateKey = key
        log("Durum: ${stateName(s.state)}, konum ${fmt(pos)}, hız ${s.playbackSpeed}")
        log("Desteklenen komutlar: " + actionNames(s.actions))
    }

    private fun describeMeta(m: MediaMetadata?) {
        if (m == null) return
        val title = m.getString(MediaMetadata.METADATA_KEY_TITLE)
        val sub = m.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?: m.getString(MediaMetadata.METADATA_KEY_ARTIST)
        val dur = m.getLong(MediaMetadata.METADATA_KEY_DURATION)
        val id = m.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
        log("İçerik: ${title ?: "?"} / ${sub ?: "-"}, süre ${if (dur > 0) fmt(dur) else "?"}, id ${id ?: "-"}")
    }

    /** Son bildirilen konum + geçen süre × hız (oynarken tahmini anlık konum). */
    fun currentPosition(): Long? {
        val s = controller?.playbackState ?: return null
        if (s.position < 0) return null
        if (s.state != PlaybackState.STATE_PLAYING) return s.position
        val elapsed = SystemClock.elapsedRealtime() - s.lastPositionUpdateTime
        return s.position + (elapsed * s.playbackSpeed).toLong()
    }

    fun status(): String {
        val c = controller ?: return "Netflix oturumu yok"
        val s = c.playbackState ?: return "durum yok"
        return "${stateName(s.state)} ${currentPosition()?.let { fmt(it) } ?: "?"}"
    }

    fun play() = cmd("Oynat") { it.transportControls.play() }
    fun pause() = cmd("Duraklat") { it.transportControls.pause() }
    fun seekBy(deltaMs: Long) = cmd("Sar ${deltaMs / 1000} sn") {
        val p = currentPosition() ?: 0L
        it.transportControls.seekTo((p + deltaMs).coerceAtLeast(0))
    }

    private fun cmd(name: String, f: (MediaController) -> Unit) {
        val c = controller
        if (c == null) { log("$name: Netflix oturumu yok"); return }
        try {
            log("→ $name gönderildi (önce: ${status()})")
            f(c)
            main.postDelayed({ log("   1 sn sonra: ${status()}") }, 1000)
        } catch (t: Throwable) {
            log("$name hata: ${t.message}")
        }
    }

    /** Kullanıcı Netflix'e geçtikten sonra kendiliğinden: duraklat → oynat → 60 sn ileri → 60 sn geri. */
    fun autoTest() {
        log("Otomatik test: 8 sn içinde Netflix'e geç ve bir bölüm oynat")
        val steps = listOf<Pair<Long, () -> Unit>>(
            8_000L to { log("Test başlıyor: ${status()}") },
            9_000L to { pause() },
            14_000L to { play() },
            19_000L to { seekBy(60_000) },
            25_000L to { seekBy(-60_000) },
            30_000L to { log("Test bitti: ${status()} — Party'ye dönüp kaydı oku") },
        )
        for ((delay, f) in steps) main.postDelayed(f, delay)
    }

    companion object {
        const val NETFLIX_PKG = "com.netflix.mediaclient"

        fun fmt(ms: Long): String {
            val t = ms / 1000
            return "%d:%02d:%02d".format(t / 3600, (t / 60) % 60, t % 60)
        }

        fun stateName(s: Int) = when (s) {
            PlaybackState.STATE_PLAYING -> "OYNUYOR"
            PlaybackState.STATE_PAUSED -> "DURAKLATILDI"
            PlaybackState.STATE_BUFFERING -> "YÜKLENİYOR"
            PlaybackState.STATE_STOPPED -> "DURDU"
            PlaybackState.STATE_NONE -> "YOK"
            PlaybackState.STATE_CONNECTING -> "BAĞLANIYOR"
            PlaybackState.STATE_ERROR -> "HATA"
            else -> "durum $s"
        }

        fun actionNames(a: Long): String {
            val names = listOf(
                PlaybackState.ACTION_PLAY to "play",
                PlaybackState.ACTION_PAUSE to "pause",
                PlaybackState.ACTION_PLAY_PAUSE to "play_pause",
                PlaybackState.ACTION_SEEK_TO to "SEEK_TO",
                PlaybackState.ACTION_FAST_FORWARD to "ileri",
                PlaybackState.ACTION_REWIND to "geri",
                PlaybackState.ACTION_SKIP_TO_NEXT to "sonraki",
                PlaybackState.ACTION_SKIP_TO_PREVIOUS to "önceki",
                PlaybackState.ACTION_STOP to "stop",
            )
            return names.filter { a and it.first != 0L }.joinToString { it.second }.ifEmpty { "hiçbiri ($a)" }
        }
    }
}
