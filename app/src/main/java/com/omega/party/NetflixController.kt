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
import android.util.Log

/** Netflix'teki bölümün kimliği. Netflix medya kimliği vermiyor: sezon/bölüm etiketi + süre kullanılır. */
data class Episode(val title: String?, val subtitle: String?, val durationMs: Long) {
    /** "S7:B3 - Ad" / "S7:E3 - Name" → (7, 3); film ise null. Dilden bağımsız. */
    val seasonEp: Pair<Int, Int>? = subtitle?.let { s ->
        Regex("""^\D{0,4}(\d+)\s*:\s*\D{0,4}(\d+)""").find(s)?.let {
            it.groupValues[1].toInt() to it.groupValues[2].toInt()
        }
    }

    val label: String get() = subtitle?.takeIf { it.isNotBlank() }?.let { s ->
        if (title != null && !s.contains(title)) "$title · $s" else s
    } ?: title ?: "?"

    fun sameAs(o: Episode): Boolean {
        val a = seasonEp; val b = o.seasonEp
        if ((a == null) != (b == null)) return false
        if (a != null && a != b) return false
        if (durationMs > 0 && o.durationMs > 0 && kotlin.math.abs(durationMs - o.durationMs) > 5_000) return false
        if (a == null && durationMs <= 0 && title != o.title) return false
        return true
    }

    fun toJson(): org.json.JSONObject = org.json.JSONObject()
        .put("t", title ?: "").put("s", subtitle ?: "").put("d", durationMs)

    companion object {
        fun fromJson(o: org.json.JSONObject?): Episode? {
            if (o == null) return null
            val t = o.optString("t").ifEmpty { null }
            val s = o.optString("s").ifEmpty { null }
            if (t == null && s == null) return null
            return Episode(t, s, o.optLong("d"))
        }
    }
}

/**
 * Resmi Netflix uygulamasının medya oturumu: durumu okur, komut gönderir. Video akışına dokunmaz.
 * [onChange] her durum/metadata değişiminde (ana iş parçacığında) çağrılır.
 */
class NetflixController(private val ctx: Context, private val onChange: () -> Unit) {

    private val msm = ctx.getSystemService(MediaSessionManager::class.java)
    private val listener = ComponentName(ctx, PartyListener::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var controller: MediaController? = null
    private var started = false

    val found get() = controller != null

    fun hasAccess(): Boolean = hasAccess(ctx)

    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        attach(list ?: emptyList())
    }

    fun start() {
        if (started) return
        try {
            msm.addOnActiveSessionsChangedListener(sessionsChanged, listener, main)
            started = true
            attach(msm.getActiveSessions(listener))
        } catch (t: Throwable) {
            Log.w(TAG, "medya oturumları okunamadı: ${t.message}")
        }
    }

    /** İzin sonradan verildiyse tekrar dener. */
    fun retryIfNeeded() { if (!started && hasAccess()) start() }

    fun stop() {
        try { msm.removeOnActiveSessionsChangedListener(sessionsChanged) } catch (_: Throwable) {}
        controller?.unregisterCallback(callback)
        controller = null
        started = false
    }

    private fun attach(list: List<MediaController>) {
        val nf = list.firstOrNull { it.packageName == NETFLIX_PKG }
        if (nf == null) {
            if (controller != null) {
                controller?.unregisterCallback(callback)
                controller = null
                onChange()
            }
            return
        }
        if (controller?.sessionToken == nf.sessionToken) return
        controller?.unregisterCallback(callback)
        controller = nf
        nf.registerCallback(callback, main)
        onChange()
    }

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = onChange()
        override fun onMetadataChanged(metadata: MediaMetadata?) = onChange()
        override fun onSessionDestroyed() {
            controller = null; onChange()
        }
    }

    val state: Int get() = controller?.playbackState?.state ?: PlaybackState.STATE_NONE
    val isPlaying get() = state == PlaybackState.STATE_PLAYING
    val isBuffering get() = state == PlaybackState.STATE_BUFFERING || state == PlaybackState.STATE_CONNECTING
    val isStable get() = state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_PAUSED

    /** Anlık tahmini konum (ms): son bildirilen konum + oynuyorsa geçen süre × hız. */
    fun position(): Long? {
        val s = controller?.playbackState ?: return null
        if (s.position < 0) return null
        if (s.state != PlaybackState.STATE_PLAYING) return s.position
        val elapsed = SystemClock.elapsedRealtime() - s.lastPositionUpdateTime
        return s.position + (elapsed * s.playbackSpeed).toLong()
    }

    fun episode(): Episode? {
        val m = controller?.metadata ?: return null
        val title = m.getString(MediaMetadata.METADATA_KEY_TITLE)
        val sub = m.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
        if (title == null && sub == null) return null
        return Episode(title, sub, m.getLong(MediaMetadata.METADATA_KEY_DURATION))
    }

    fun play() = safe { it.transportControls.play() }
    fun pause() = safe { it.transportControls.pause() }
    fun seekTo(ms: Long) = safe { it.transportControls.seekTo(ms.coerceAtLeast(0)) }

    private fun safe(f: (MediaController) -> Unit): Boolean {
        val c = controller ?: return false
        return try { f(c); true } catch (t: Throwable) { Log.w(TAG, "komut hatası: ${t.message}"); false }
    }

    companion object {
        private const val TAG = "PartyNetflix"
        const val NETFLIX_PKG = "com.netflix.mediaclient"

        fun hasAccess(ctx: Context): Boolean {
            val enabled = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: ""
            return enabled.contains(ctx.packageName)
        }

        /** Yalnızca Netflix bağlantıları açılır (karşıdan gelen adres de bununla süzülür). */
        fun isNetflixUrl(url: String): Boolean {
            val u = try { android.net.Uri.parse(url) } catch (_: Throwable) { return false }
            val host = u.host ?: return false
            return u.scheme == "https" && (host == "netflix.com" || host.endsWith(".netflix.com"))
        }

        /** Netflix'i verilen sayfada açan intent (uygulama yoksa tarayıcı). */
        fun openIntent(ctx: Context, url: String): android.content.Intent {
            val view = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            val nf = android.content.Intent(view).setPackage(NETFLIX_PKG)
            return if (nf.resolveActivity(ctx.packageManager) != null) nf else view
        }

        /**
         * Tanı: Netflix medya oturumunun verdiği HER ŞEY (standart dışı alanlar dahil).
         * Amaç bölüm kimliğinin gizli bir alanda olup olmadığını görmek. Video akışına dokunmaz.
         */
        fun dump(ctx: Context): String {
            if (!hasAccess(ctx)) return "Bildirim erişimi yok (kurulum 1. adım)."
            val msm = ctx.getSystemService(MediaSessionManager::class.java)
            val list = try { msm.getActiveSessions(ComponentName(ctx, PartyListener::class.java)) }
                catch (t: Throwable) { return "Okunamadı: ${t.message}" }
            val c = list.firstOrNull { it.packageName == NETFLIX_PKG }
                ?: return "Netflix medya oturumu yok. Netflix'te bir bölüm oynatıp tekrar dene.\nOturumlar: " +
                    list.joinToString { it.packageName }.ifEmpty { "yok" }
            val sb = StringBuilder()
            fun bundle(name: String, b: android.os.Bundle?) {
                if (b == null || b.isEmpty) { sb.append("$name: boş\n"); return }
                for (k in b.keySet().sorted()) {
                    @Suppress("DEPRECATION") val v = b.get(k)
                    sb.append("$name[$k] = ${describe(v)}\n")
                }
            }
            sb.append("Oturum etiketi: ${try { c.tag } catch (_: Throwable) { "?" }}\n")
            sb.append("sessionActivity: ${c.sessionActivity?.creatorPackage ?: "yok"}\n")
            bundle("extras", c.extras)
            val m = c.metadata
            if (m == null) sb.append("metadata: yok\n") else {
                for (k in m.keySet().sorted()) {
                    val v: Any? = m.getText(k) ?: m.getBitmap(k)?.let { "resim ${it.width}x${it.height}" }
                        ?: m.getRating(k) ?: m.getLong(k)
                    sb.append("metadata[${k.removePrefix("android.media.metadata.")}] = ${describe(v)}\n")
                }
                sb.append("description.mediaId = ${m.description?.mediaId}\n")
                sb.append("description.mediaUri = ${m.description?.mediaUri}\n")
                bundle("description.extras", m.description?.extras)
            }
            val ps = c.playbackState
            if (ps != null) {
                sb.append("state=${ps.state} pos=${ps.position} actions=${ps.actions} activeQueueItemId=${ps.activeQueueItemId}\n")
                bundle("playbackState.extras", ps.extras)
                for (a in ps.customActions) sb.append("customAction: ${a.action} / ${a.name}\n").also { bundle("  ca.extras", a.extras) }
            }
            sb.append("queueTitle: ${c.queueTitle}\n")
            c.queue?.take(5)?.forEach { q ->
                sb.append("queue[${q.queueId}] ${q.description.title} id=${q.description.mediaId} uri=${q.description.mediaUri}\n")
                bundle("  q.extras", q.description.extras)
            }
            return sb.toString()
        }

        private fun describe(v: Any?): String = when (v) {
            null -> "null"
            is android.os.Bundle -> "{" + v.keySet().joinToString { k -> @Suppress("DEPRECATION") "$k=${v.get(k)}" } + "}"
            is Array<*> -> v.joinToString(prefix = "[", postfix = "]")
            is IntArray -> v.joinToString(prefix = "[", postfix = "]")
            is LongArray -> v.joinToString(prefix = "[", postfix = "]")
            else -> v.toString().take(300)
        }

        fun fmt(ms: Long): String {
            val t = ms / 1000
            return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, (t / 60) % 60, t % 60)
            else "%d:%02d".format(t / 60, t % 60)
        }
    }
}
