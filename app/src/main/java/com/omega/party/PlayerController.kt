package com.omega.party

import android.app.Notification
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

/**
 * Oynatılan içeriğin kimliği. Uygulamalar medya kimliği vermiyor (Netflix'te MEDIA_ID boş):
 * uygulama + (Netflix'te) sezon/bölüm etiketi + süre kullanılır.
 * [pkg] boşsa karşı taraf eski sürümdür (0.4 ve öncesi, yalnız Netflix).
 */
data class Episode(val title: String?, val subtitle: String?, val durationMs: Long, val pkg: String = "") {

    private val isNetflix get() = pkg.isEmpty() || pkg in Platforms.NETFLIX.pkgs

    /** "S7:B3 - Ad" / "S7:E3 - Name" → (7, 3); film ise null. Dilden bağımsız. Yalnızca Netflix biçimi. */
    val seasonEp: Pair<Int, Int>? = if (!isNetflix) null else subtitle?.let { s ->
        Regex("""^\D{0,4}(\d+)\s*:\s*\D{0,4}(\d+)""").find(s)?.let {
            it.groupValues[1].toInt() to it.groupValues[2].toInt()
        }
    }

    /** Aynı platformun farklı paketleri (YouTube / ReVanced) aynı sayılır. */
    private val platformKey get() = Platforms.byPackage(pkg)?.name ?: pkg

    val label: String get() = subtitle?.takeIf { it.isNotBlank() }?.let { s ->
        if (title != null && !s.contains(title)) "$title · $s" else s
    } ?: title ?: "?"

    fun sameAs(o: Episode): Boolean {
        if (pkg.isNotEmpty() && o.pkg.isNotEmpty() && platformKey != o.platformKey) return false
        val a = seasonEp; val b = o.seasonEp
        if ((a == null) != (b == null)) return false
        if (a != null && a != b) return false
        if (durationMs > 0 && o.durationMs > 0 && kotlin.math.abs(durationMs - o.durationMs) > 5_000) return false
        if (a == null && durationMs <= 0 && title != o.title) return false
        return true
    }

    fun toJson(): org.json.JSONObject = org.json.JSONObject()
        .put("t", title ?: "").put("s", subtitle ?: "").put("d", durationMs).put("p", pkg)

    companion object {
        fun fromJson(o: org.json.JSONObject?): Episode? {
            if (o == null) return null
            val t = o.optString("t").ifEmpty { null }
            val s = o.optString("s").ifEmpty { null }
            if (t == null && s == null) return null
            return Episode(t, s, o.optLong("d"), o.optString("p"))
        }
    }
}

/**
 * Telefonda video oynatan uygulamanın (Netflix, YouTube, TV+, …) medya oturumu: durumu okur, komut gönderir.
 * Video akışına dokunmaz. Birden çok oturum varsa: oynayan > bilinen video uygulaması > en son etkin olan.
 * [onChange] her durum/metadata/uygulama değişiminde (ana iş parçacığında) çağrılır.
 */
class PlayerController(private val ctx: Context, private val onChange: () -> Unit) {

    private val msm = ctx.getSystemService(MediaSessionManager::class.java)
    private val listener = ComponentName(ctx, PartyListener::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var controller: MediaController? = null
    private var started = false

    val found get() = controller != null
    /** Her yeni oturuma bağlanışta artar (motor ilk geçişleri kullanıcı olayı saymasın diye). */
    var serial = 0
        private set
    val pkg: String? get() = controller?.packageName
    val appName: String get() = Platforms.appName(ctx, pkg)

    /** Uygulama sarmayı (seekTo) destekliyor mu? Bilinmiyorsa (durum yok) evet sayılır. */
    val canSeek: Boolean get() {
        val s = controller?.playbackState ?: return true
        return s.actions and PlaybackState.ACTION_SEEK_TO != 0L || s.state == PlaybackState.STATE_BUFFERING
    }

    fun hasAccess(): Boolean = hasAccess(ctx)

    private val sessionsChanged = MediaSessionManager.OnActiveSessionsChangedListener { _ -> refresh() }

    fun start() {
        if (started) return
        try {
            msm.addOnActiveSessionsChangedListener(sessionsChanged, listener, main)
            started = true
            refresh()
        } catch (t: Throwable) {
            Log.w(TAG, "medya oturumları okunamadı: ${t.message}")
        }
    }

    /** İzin sonradan verildiyse başlatır; başlamışsa oturum seçimini tazeler (başka uygulama oynamaya başladıysa). */
    fun tick() {
        if (!started) { if (hasAccess()) start(); return }
        refresh()
    }

    private fun refresh() {
        try { attach(sessions(ctx)) } catch (_: Throwable) {}
    }

    fun stop() {
        try { msm.removeOnActiveSessionsChangedListener(sessionsChanged) } catch (_: Throwable) {}
        controller?.unregisterCallback(callback)
        controller = null
        started = false
    }

    private fun pick(list: List<MediaController>): MediaController? {
        // sistem oturumları (telecom "HeadsetMediaButton" vb.) oynatıcı değil
        val cands = list.filter { it.packageName != ctx.packageName && !Platforms.isAudio(it.packageName) &&
            !it.packageName.startsWith("com.android.server") && it.packageName != "android" }
        if (cands.isEmpty()) return null
        fun playing(c: MediaController) = c.playbackState?.state == PlaybackState.STATE_PLAYING
        fun known(c: MediaController) = Platforms.byPackage(c.packageName) != null
        val cur = controller?.let { c -> cands.firstOrNull { it.sessionToken == c.sessionToken } }
        val playingOnes = cands.filter(::playing)
        // mevcut oturum oynuyorsa ya da başka oynayan yoksa ondan ayrılma (duraklatınca kaybolmasın)
        if (cur != null && (playing(cur) || playingOnes.isEmpty())) return cur
        return playingOnes.firstOrNull(::known) ?: playingOnes.firstOrNull()
            ?: cands.firstOrNull(::known) ?: cands.first()
    }

    private fun attach(list: List<MediaController>) {
        val next = pick(list)
        if (next == null) {
            if (controller != null) {
                controller?.unregisterCallback(callback)
                controller = null
                onChange()
            }
            return
        }
        if (controller?.sessionToken == next.sessionToken) return
        controller?.unregisterCallback(callback)
        controller = next
        serial++
        next.registerCallback(callback, main)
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
        val c = controller ?: return null
        val m = c.metadata ?: return null
        val title = m.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: m.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
        val sub = m.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?: m.getString(MediaMetadata.METADATA_KEY_ARTIST)
        if (title == null && sub == null) return null
        return Episode(title, sub, m.getLong(MediaMetadata.METADATA_KEY_DURATION), c.packageName)
    }

    fun play() = safe { it.transportControls.play() }
    fun pause() = safe { it.transportControls.pause() }
    fun seekTo(ms: Long) = safe { it.transportControls.seekTo(ms.coerceAtLeast(0)) }

    private fun safe(f: (MediaController) -> Unit): Boolean {
        val c = controller ?: return false
        return try { f(c); true } catch (t: Throwable) { Log.w(TAG, "komut hatası: ${t.message}"); false }
    }

    companion object {
        private const val TAG = "PartyPlayer"

        fun hasAccess(ctx: Context): Boolean {
            val enabled = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: ""
            return enabled.contains(ctx.packageName)
        }

        /**
         * Tanı: telefondaki TÜM medya oturumları ve her birinin verdiği her şey (standart dışı alanlar dahil).
         * Yeni bir uygulamanın Party ile çalışıp çalışmayacağını görmek için. Video akışına dokunmaz.
         */
        fun dump(ctx: Context): String {
            if (!hasAccess(ctx)) return "Bildirim erişimi yok (kurulum 1. adım)."
            val list = try { sessions(ctx) } catch (t: Throwable) { return "Okunamadı: ${t.message}" }
            val sb = StringBuilder()
            if (list.isEmpty()) sb.append("Hiç medya oturumu yok.\n\n")
            for (c in list) {
                sb.append("━━ ${Platforms.appName(ctx, c.packageName)} (${c.packageName})")
                if (Platforms.isAudio(c.packageName)) sb.append(" — müzik, yok sayılır")
                if (c.sessionToken in fromNotif) sb.append(" — bildirimden")
                sb.append("\n")
                dumpOne(c, sb)
                sb.append("\n")
            }
            dumpAudio(ctx, sb)
            dumpNotifications(ctx, sb)
            return sb.toString()
        }

        /** Son [sessions] çağrısında yalnız bildirimden bulunan oturumlar (tanı için). */
        @Volatile private var fromNotif: Set<android.media.session.MediaSession.Token> = emptySet()

        /**
         * Etkin medya oturumları + bildirimlere iliştirilmiş ama "etkin" yapılmamış oturumlar.
         * Bazı uygulamalar oturumu yalnız bildirime bağlıyor; getActiveSessions onları vermiyor.
         */
        fun sessions(ctx: Context): List<MediaController> {
            val msm = ctx.getSystemService(MediaSessionManager::class.java)
            val active = msm.getActiveSessions(ComponentName(ctx, PartyListener::class.java))
            val seen = active.map { it.sessionToken }.toMutableSet()
            val extra = PartyListener.mediaTokens().mapNotNull { (_, t) ->
                if (!seen.add(t)) null else try { MediaController(ctx, t) } catch (_: Throwable) { null }
            }
            fromNotif = extra.map { it.sessionToken }.toSet()
            return active + extra
        }

        /** Şu an ses çalan oynatıcılar (uygulama adı Android'ce gizli; yalnız tür). */
        private fun dumpAudio(ctx: Context, sb: StringBuilder) {
            val am = ctx.getSystemService(android.media.AudioManager::class.java)
            val list = try { am.activePlaybackConfigurations } catch (_: Throwable) { emptyList() }
            sb.append("━━ Ses çalan oynatıcılar: ${list.size}\n")
            for (p in list) sb.append("kullanım=${p.audioAttributes.usage} içerik=${p.audioAttributes.contentType}\n")
            sb.append("\n")
        }

        /** Video/medya uygulamalarının bildirimleri: başlık, düğmeler, iliştirilmiş oturum. */
        private fun dumpNotifications(ctx: Context, sb: StringBuilder) {
            if (PartyListener.instance == null) { sb.append("━━ Bildirimler: dinleyici bağlı değil\n"); return }
            val all = PartyListener.notifications().filter { n ->
                val p = n.packageName
                val no = n.notification
                p != ctx.packageName && !p.startsWith("android") && !p.startsWith("com.android") &&
                    (Platforms.byPackage(p) != null || no.category == Notification.CATEGORY_TRANSPORT ||
                        no.extras?.containsKey(Notification.EXTRA_MEDIA_SESSION) == true)
            }
            sb.append("━━ Video uygulaması bildirimleri: ${all.size}\n")
            for (n in all) {
                val no = n.notification
                val ex = no.extras
                sb.append("• ${Platforms.appName(ctx, n.packageName)} (${n.packageName}) kategori=${no.category} sürekli=${n.isOngoing}\n")
                sb.append("  başlık=${ex?.getCharSequence(Notification.EXTRA_TITLE)} metin=${ex?.getCharSequence(Notification.EXTRA_TEXT)}\n")
                sb.append("  şablon=${ex?.getString(Notification.EXTRA_TEMPLATE)} " +
                    "oturum=${if (ex?.containsKey(Notification.EXTRA_MEDIA_SESSION) == true) "VAR" else "yok"}\n")
                no.actions?.forEach { a -> sb.append("  düğme: ${a.title}\n") }
            }
        }

        private fun dumpOne(c: MediaController, sb: StringBuilder) {
            fun bundle(name: String, b: android.os.Bundle?) {
                if (b == null || b.isEmpty) { sb.append("$name: boş\n"); return }
                for (k in b.keySet().sorted()) {
                    @Suppress("DEPRECATION") val v = b.get(k)
                    sb.append("$name[$k] = ${describe(v)}\n")
                }
            }
            val ps = c.playbackState
            if (ps != null) {
                val a = ps.actions
                fun has(f: Long) = if (a and f != 0L) "✓" else "✗"
                sb.append("Durum: ${stateName(ps.state)} · konum ${if (ps.position >= 0) fmt(ps.position) else "yok"}\n")
                sb.append("Komutlar: oynat ${has(PlaybackState.ACTION_PLAY)} duraklat ${has(PlaybackState.ACTION_PAUSE)} " +
                    "sar ${has(PlaybackState.ACTION_SEEK_TO)}\n")
            } else sb.append("Durum: yok\n")
            sb.append("Oturum etiketi: ${try { c.tag } catch (_: Throwable) { "?" }}\n")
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
            if (ps != null) {
                sb.append("actions=${ps.actions} activeQueueItemId=${ps.activeQueueItemId}\n")
                bundle("playbackState.extras", ps.extras)
                for (a in ps.customActions) sb.append("customAction: ${a.action} / ${a.name}\n").also { bundle("  ca.extras", a.extras) }
            }
            c.queue?.take(3)?.forEach { q ->
                sb.append("queue[${q.queueId}] ${q.description.title} id=${q.description.mediaId}\n")
            }
        }

        private fun stateName(s: Int) = when (s) {
            PlaybackState.STATE_PLAYING -> "OYNUYOR"
            PlaybackState.STATE_PAUSED -> "DURAKLATILDI"
            PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> "YÜKLENİYOR"
            PlaybackState.STATE_STOPPED -> "DURDU"
            PlaybackState.STATE_NONE -> "YOK"
            else -> "durum $s"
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
