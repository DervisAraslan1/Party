package com.omega.party

import android.content.Context
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import kotlin.math.abs

/**
 * Senkron mantığı.
 * - Lokal: Netflix medya oturumundaki geçişlerden play/pause/seek olayı çıkarır ve röleye yollar.
 * - Uzak: gelen komutu gecikme telafisiyle Netflix'e uygular; uygularken kısa süre lokal olayları bastırır (echo yok).
 * - Host her 10 sn'de wt_sync yollar; izleyenlerde kayma > 2 sn ise düzeltilir.
 * Mesaj: { type: wt_play|wt_pause|wt_seek|wt_sync, t: ms, playing, sentAt: sunucu saati ms, ep: {t,s,d} }
 */
class SyncEngine(private val ctx: Context) {

    var client: SyncClient? = null
    val netflix = NetflixController(ctx, ::onNetflixChange)

    private val main = Handler(Looper.getMainLooper())

    // Lokal olay algılama için son gözlem
    private var lastStable: Int? = null          // PLAYING / PAUSED
    private var lastPos = 0L
    private var lastAt = 0L                      // elapsedRealtime
    private var lastAdvancing = false
    private var lastEp: Episode? = null
    private var suppressUntil = 0L
    private var lastLocalSent = 0L             // kendi olayımızı yolladığımız an (yarışan wt_sync'i yok saymak için)

    // Netflix yüklenirken (BUFFERING) komut kabul etmiyor: hazır olunca uygulanacak
    private var pending: (() -> Unit)? = null
    private var pendingUntil = 0L

    fun start() {
        netflix.start()
        main.post(ticker)
        main.postDelayed(hostSync, SYNC_EVERY)
    }

    fun stop() {
        main.removeCallbacksAndMessages(null)
        netflix.stop()
    }

    // --- Lokal taraf -----------------------------------------------------------------

    private fun onNetflixChange() {
        updateLabels()
        val now = SystemClock.elapsedRealtime()
        val pos = netflix.position()
        if (!netflix.found || pos == null) { lastAt = 0; lastStable = null; return }
        val st = netflix.state

        val ep = netflix.episode()
        if (ep != null && (lastEp == null || !ep.sameAs(lastEp!!))) {
            val switched = lastEp != null
            lastEp = ep
            lastAt = 0  // yeni bölümde konum sıfırlanır: sıçrama sayma
            if (switched && now >= suppressUntil) sendEp(ep)
        } else if (ep != null) lastEp = ep

        pending?.let { p ->
            if (netflix.isStable) { pending = null; if (now < pendingUntil) p() }
        }

        if (now >= suppressUntil && lastAt > 0) {
            val expected = lastPos + if (lastAdvancing) now - lastAt else 0
            val playingNow = st == PlaybackState.STATE_PLAYING ||
                (netflix.isBuffering && lastStable == PlaybackState.STATE_PLAYING)
            when {
                abs(pos - expected) > SEEK_DETECT -> sendCmd("wt_seek", pos, playingNow)
                st == PlaybackState.STATE_PLAYING && lastStable == PlaybackState.STATE_PAUSED -> sendCmd("wt_play", pos, true)
                st == PlaybackState.STATE_PAUSED && lastStable == PlaybackState.STATE_PLAYING -> sendCmd("wt_pause", pos, false)
            }
        }
        lastPos = pos
        lastAt = now
        lastAdvancing = st == PlaybackState.STATE_PLAYING
        if (netflix.isStable) lastStable = st
    }

    private fun sendCmd(type: String, pos: Long, playing: Boolean) {
        val c = client ?: return
        if (PartyState.others.isEmpty()) return
        val m = JSONObject().put("type", type).put("t", pos).put("playing", playing).put("sentAt", c.serverNow())
        lastEp?.let { m.put("ep", it.toJson()) }
        c.send(m)
        lastLocalSent = SystemClock.elapsedRealtime()
        PartyState.syncLabel = when (type) {
            "wt_play" -> "Sen oynattın (${NetflixController.fmt(pos)})"
            "wt_pause" -> "Sen duraklattın (${NetflixController.fmt(pos)})"
            else -> "Sen sardın → ${NetflixController.fmt(pos)}"
        }
        PartyState.changed()
    }

    private fun sendEp(ep: Episode) {
        val c = client ?: return
        c.send(JSONObject().put("type", "ep").put("ep", ep.toJson()).put("sentAt", c.serverNow()))
    }

    // --- Uzak taraf ------------------------------------------------------------------

    fun onRemote(m: JSONObject) {
        val type = m.optString("type")
        val name = m.optString("name", "?")
        val theirEp = Episode.fromJson(m.optJSONObject("ep"))
        val myEp = netflix.episode()

        if (type == "ep") {
            if (theirEp != null && (myEp == null || !theirEp.sameAs(myEp))) {
                Notifications.episode(ctx, name, theirEp.label)
                PartyState.syncLabel = "$name şuna geçti: ${theirEp.label}"
                PartyState.changed()
            }
            return
        }
        if (!type.startsWith("wt_")) return

        if (!netflix.found) {
            PartyState.syncLabel = "$name: ${verb(type)} — sende Netflix açık değil"
            PartyState.changed()
            return
        }
        if (theirEp != null && myEp != null && !theirEp.sameAs(myEp)) {
            Notifications.episode(ctx, name, theirEp.label)
            PartyState.syncLabel = "$name farklı bölümde: ${theirEp.label}"
            PartyState.changed()
            return
        }

        val c = client ?: return
        val latency = (c.serverNow() - m.optLong("sentAt", c.serverNow())).coerceIn(0, 5_000)
        val t = m.optLong("t")
        val playing = m.optBoolean("playing", type == "wt_play")
        val target = if (playing) t + latency else t

        val action: () -> Unit = when (type) {
            "wt_play" -> { { applyState(true, target); label("$name oynattı") } }
            "wt_pause" -> { { applyState(false, target); label("$name duraklattı") } }
            "wt_seek" -> { { applySeek(target, playing); label("$name sardı → ${NetflixController.fmt(target)}") } }
            "wt_sync" -> {
                // az önce kendimiz bir şey yaptıysak, o yoldayken yollanmış eski senkron bunu geri almasın
                if (SystemClock.elapsedRealtime() - lastLocalSent < 3_000) return
                { applySync(target, playing, name) }
            }
            else -> return
        }
        if (netflix.isBuffering) {
            pending = action
            pendingUntil = SystemClock.elapsedRealtime() + 10_000
        } else action()
    }

    private fun applyState(play: Boolean, target: Long) {
        val pos = netflix.position() ?: 0
        suppress(play, target)
        if (abs(pos - target) > SEEK_APPLY) netflix.seekTo(target)
        if (play) netflix.play() else netflix.pause()
    }

    private fun applySeek(target: Long, play: Boolean) {
        suppress(play, target)
        netflix.seekTo(target)
        if (play && !netflix.isPlaying) netflix.play()
        if (!play && netflix.isPlaying) netflix.pause()
    }

    private fun applySync(target: Long, playing: Boolean, name: String) {
        if (playing != netflix.isPlaying) {
            applyState(playing, target)
            label("Senkron: ${if (playing) "oynatıldı" else "duraklatıldı"} ($name ile)")
            return
        }
        val pos = netflix.position() ?: return
        val drift = pos - target
        if (abs(drift) > DRIFT_FIX) {
            suppress(playing, target)
            netflix.seekTo(target)
            label("Kayma düzeltildi: %.1f sn".format(drift / 1000.0))
        } else {
            label("Senkron ✓ (fark %.1f sn)".format(drift / 1000.0))
        }
    }

    /** Uzak komut uygulanırken Netflix'ten gelecek geçişleri lokal olay sanma. */
    private fun suppress(play: Boolean, target: Long) {
        val now = SystemClock.elapsedRealtime()
        suppressUntil = now + SUPPRESS_MS
        lastStable = if (play) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        lastPos = target
        lastAt = now
        lastAdvancing = play
    }

    private fun label(s: String) { PartyState.syncLabel = s; PartyState.changed() }

    private fun verb(type: String) = when (type) {
        "wt_play" -> "oynattı"; "wt_pause" -> "duraklattı"; "wt_seek" -> "sardı"; else -> "senkron"
    }

    // --- Host senkronu ve etiketler ----------------------------------------------------

    /** Yeni biri katılınca ya da 10 sn'de bir: host kendi durumunu yollar. */
    fun sendSyncNow() {
        val c = client ?: return
        if (!PartyState.isHost || PartyState.others.isEmpty() || !netflix.found || !netflix.isStable) return
        val pos = netflix.position() ?: return
        val m = JSONObject().put("type", "wt_sync").put("t", pos).put("playing", netflix.isPlaying)
            .put("sentAt", c.serverNow())
        netflix.episode()?.let { m.put("ep", it.toJson()) }
        c.send(m)
    }

    private val hostSync = object : Runnable {
        override fun run() {
            sendSyncNow()
            main.postDelayed(this, SYNC_EVERY)
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            netflix.retryIfNeeded()
            updateLabels()
            PartyState.changed()
            main.postDelayed(this, 1000)
        }
    }

    private fun updateLabels() {
        PartyState.netflixFound = netflix.found
        if (!netflix.found) {
            PartyState.netflixLabel = if (netflix.hasAccess()) "Netflix'te bir bölüm aç" else "İzin gerekli"
            PartyState.episodeLabel = null
            return
        }
        val st = when (netflix.state) {
            PlaybackState.STATE_PLAYING -> "Oynuyor"
            PlaybackState.STATE_PAUSED -> "Duraklatıldı"
            PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> "Yükleniyor"
            else -> "Hazır"
        }
        PartyState.netflixLabel = "$st · ${netflix.position()?.let { NetflixController.fmt(it) } ?: "-"}"
        PartyState.episodeLabel = netflix.episode()?.label
    }

    companion object {
        private const val SEEK_DETECT = 2_500L   // lokal: beklenenden bu kadar sapma = kullanıcı sardı
        private const val SEEK_APPLY = 1_500L    // uzak play/pause: fark bundan büyükse önce sar
        private const val DRIFT_FIX = 2_000L     // host senkronunda düzeltme eşiği
        private const val SUPPRESS_MS = 2_000L
        private const val SYNC_EVERY = 10_000L
    }
}
