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
 * - Lokal: video uygulamasının medya oturumundaki geçişlerden play/pause/seek olayı çıkarır ve röleye yollar.
 * - Uzak: gelen komutu gecikme telafisiyle uygulamaya uygular; uygularken kısa süre lokal olayları bastırır (echo yok).
 * - Host her 10 sn'de wt_sync yollar; izleyenlerde kayma > 2 sn ise düzeltilir.
 * Mesaj: { type: wt_play|wt_pause|wt_seek|wt_sync, t: ms, playing, sentAt: sunucu saati ms, ep: {t,s,d} }
 */
class SyncEngine(private val ctx: Context) {

    var client: SyncClient? = null
    val player = PlayerController(ctx, ::onPlayerChange)

    private val main = Handler(Looper.getMainLooper())

    // Lokal olay algılama için son gözlem
    private var lastStable: Int? = null          // PLAYING / PAUSED
    private var lastPos = 0L
    private var lastAt = 0L                      // elapsedRealtime
    private var lastAdvancing = false
    private var lastEp: Episode? = null
    private var suppressUntil = 0L
    // Uzak komut sonrası beklenen durum: oynatıcı buna ulaşınca bastırma kısa bir kuyrukla biter.
    // (Netflix anında uyguluyor, YouTube vb. 2-3 sn sürebiliyor: sabit süre yansımaya yol açıyordu.)
    private var settlePlay: Boolean? = null
    private var settleTarget = 0L
    private var settleAt = 0L
    // Sarma adayı: sıçrama görülünce hemen yollanmaz; SEEK_CONFIRM sonra konum hâlâ yeni yerdeyse yollanır.
    // (YouTube arka plana geçerken bir anlık 0 bildirip geri dönüyor: bu sahte sarma sayılmasın.)
    private var seekOriginPos = 0L
    private var seekOriginAt = 0L
    private var seekOriginPlaying = false
    private var seekPending = false
    private var lastSerial = -1                 // hangi medya oturumuna bağlıyız (değişince ısınma süresi)
    private var lastLocalSent = 0L             // kendi olayımızı yolladığımız an (yarışan wt_sync'i yok saymak için)

    // Uygulama yüklenirken (BUFFERING) komut kabul etmiyor: hazır olunca uygulanacak
    private var pending: (() -> Unit)? = null
    private var pendingUntil = 0L

    fun start() {
        player.start()
        main.post(ticker)
        main.postDelayed(hostSync, SYNC_EVERY)
    }

    fun stop() {
        main.removeCallbacksAndMessages(null)
        player.stop()
    }

    // --- Lokal taraf -----------------------------------------------------------------

    private fun onPlayerChange() {
        updateLabels()
        val now = SystemClock.elapsedRealtime()
        val pos = player.position()
        if (!player.found || pos == null) { lastAt = 0; lastStable = null; return }
        val st = player.state

        // yeni oturum (uygulama açıldı/değişti): ilk konum raporları sıçrayabiliyor (YouTube önce 0 diyor)
        if (player.serial != lastSerial) {
            lastSerial = player.serial
            lastAt = 0; lastStable = null
            suppressUntil = maxOf(suppressUntil, now + ATTACH_GRACE)
        }

        val ep = player.episode()
        if (ep != null && (lastEp == null || !ep.sameAs(lastEp!!))) {
            val switched = lastEp != null
            lastEp = ep
            lastAt = 0  // yeni bölümde konum sıfırlanır: sıçrama sayma
            if (switched && now >= suppressUntil) sendEp(ep)
        } else if (ep != null) lastEp = ep

        pending?.let { p ->
            if (player.isStable) { pending = null; if (now < pendingUntil) p() }
        }

        settlePlay?.let { play ->
            val exp = settleTarget + if (play) now - settleAt else 0
            if (now >= suppressUntil) settlePlay = null
            else if (player.isStable && player.isPlaying == play && abs(pos - exp) < SEEK_DETECT) {
                settlePlay = null
                suppressUntil = now + SETTLE_TAIL
            }
        }

        if (now >= suppressUntil && lastAt > 0) {
            val expected = lastPos + if (lastAdvancing) now - lastAt else 0
            val playingNow = st == PlaybackState.STATE_PLAYING ||
                (player.isBuffering && lastStable == PlaybackState.STATE_PLAYING)
            when {
                abs(pos - expected) > SEEK_DETECT -> seekCandidate(expected, now, playingNow)
                st == PlaybackState.STATE_PLAYING && lastStable == PlaybackState.STATE_PAUSED -> sendCmd("wt_play", pos, true)
                st == PlaybackState.STATE_PAUSED && lastStable == PlaybackState.STATE_PLAYING -> sendCmd("wt_pause", pos, false)
            }
        }
        lastPos = pos
        lastAt = now
        lastAdvancing = st == PlaybackState.STATE_PLAYING
        if (player.isStable) lastStable = st
    }

    private fun seekCandidate(expected: Long, now: Long, playing: Boolean) {
        if (!seekPending) {
            // ilk sıçrama: sıçramadan önceki çizgiyi sakla (geri dönerse olay yok)
            seekOriginPos = expected; seekOriginAt = now; seekOriginPlaying = lastAdvancing
            seekPending = true
        }
        main.removeCallbacks(confirmSeek)
        main.postDelayed(confirmSeek, SEEK_CONFIRM)
    }

    private val confirmSeek = Runnable {
        seekPending = false
        val now = SystemClock.elapsedRealtime()
        if (now < suppressUntil || !player.found) return@Runnable
        val pos = player.position() ?: return@Runnable
        val origin = seekOriginPos + if (seekOriginPlaying) now - seekOriginAt else 0
        if (abs(pos - origin) < SEEK_DETECT) return@Runnable   // eski yerine döndü: geçici rapor
        // duraklatılmış ve 0'da görünürken gelen sıçrama: arkadaki uygulama (YouTube) konumu 0 bildiriyordu,
        // öne gelince gerçek konumu söyledi; kullanıcı sarması değil
        if (!seekOriginPlaying && seekOriginPos < 1_000) return@Runnable
        sendCmd("wt_seek", pos, player.isPlaying || player.isBuffering)
    }

    private fun sendCmd(type: String, pos: Long, playing: Boolean) {
        val c = client ?: return
        if (PartyState.others.isEmpty()) return
        val m = JSONObject().put("type", type).put("t", pos).put("playing", playing).put("sentAt", c.serverNow())
        lastEp?.let { m.put("ep", it.toJson()) }
        c.send(m)
        lastLocalSent = SystemClock.elapsedRealtime()
        PartyState.syncLabel = when (type) {
            "wt_play" -> "Sen oynattın (${PlayerController.fmt(pos)})"
            "wt_pause" -> "Sen duraklattın (${PlayerController.fmt(pos)})"
            else -> "Sen sardın → ${PlayerController.fmt(pos)}"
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
        val myEp = player.episode()

        if (type == "ep") {
            if (theirEp != null && (myEp == null || !theirEp.sameAs(myEp))) {
                Notifications.episode(ctx, name, where(theirEp, myEp), theirEp.pkg)
                PartyState.syncLabel = "$name şuna geçti: ${where(theirEp, myEp)}"
                PartyState.changed()
            }
            return
        }
        if (!type.startsWith("wt_")) return

        if (!player.found) {
            PartyState.syncLabel = "$name: ${verb(type)} — sende açık bir video yok"
            PartyState.changed()
            return
        }
        if (theirEp != null && myEp != null && !theirEp.sameAs(myEp)) {
            Notifications.episode(ctx, name, where(theirEp, myEp), theirEp.pkg)
            PartyState.syncLabel = "$name farklı içerikte: ${where(theirEp, myEp)}"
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
            "wt_seek" -> { { applySeek(target, playing); label("$name sardı → ${PlayerController.fmt(target)}" +
                if (player.canSeek) "" else " (${player.appName} sarmayı desteklemiyor)") } }
            "wt_sync" -> {
                // az önce kendimiz bir şey yaptıysak, o yoldayken yollanmış eski senkron bunu geri almasın
                if (SystemClock.elapsedRealtime() - lastLocalSent < 3_000) return
                { applySync(target, playing, name) }
            }
            else -> return
        }
        if (player.isBuffering) {
            pending = action
            pendingUntil = SystemClock.elapsedRealtime() + 10_000
        } else action()
    }

    private fun applyState(play: Boolean, target: Long) {
        val pos = player.position() ?: 0
        suppress(play, target)
        if (abs(pos - target) > SEEK_APPLY) player.seekTo(target)
        if (play) player.play() else player.pause()
    }

    private fun applySeek(target: Long, play: Boolean) {
        suppress(play, target)
        player.seekTo(target)
        if (play && !player.isPlaying) player.play()
        if (!play && player.isPlaying) player.pause()
    }

    private fun applySync(target: Long, playing: Boolean, name: String) {
        if (playing != player.isPlaying) {
            applyState(playing, target)
            label("Senkron: ${if (playing) "oynatıldı" else "duraklatıldı"} ($name ile)")
            return
        }
        val pos = player.position() ?: return
        val drift = pos - target
        if (abs(drift) > DRIFT_FIX) {
            suppress(playing, target)
            player.seekTo(target)
            label("Kayma düzeltildi: %.1f sn".format(drift / 1000.0))
        } else {
            label("Senkron ✓ (fark %.1f sn)".format(drift / 1000.0))
        }
    }

    /** Uzak komut uygulanırken uygulamadan gelecek geçişleri lokal olay sanma. */
    private fun suppress(play: Boolean, target: Long) {
        val now = SystemClock.elapsedRealtime()
        suppressUntil = now + SUPPRESS_MAX
        seekPending = false; main.removeCallbacks(confirmSeek)
        settlePlay = play; settleTarget = target; settleAt = now
        lastStable = if (play) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        lastPos = target
        lastAt = now
        lastAdvancing = play
    }

    /** Karşı taraf başka uygulamadaysa adını da yaz ("YouTube: Video adı"). */
    private fun where(their: Episode, mine: Episode?): String =
        if (their.pkg.isNotEmpty() && their.pkg != (mine?.pkg ?: player.pkg))
            "${Platforms.appName(ctx, their.pkg)}: ${their.label}" else their.label

    private fun label(s: String) { PartyState.syncLabel = s; PartyState.changed() }

    private fun verb(type: String) = when (type) {
        "wt_play" -> "oynattı"; "wt_pause" -> "duraklattı"; "wt_seek" -> "sardı"; else -> "senkron"
    }

    // --- Host senkronu ve etiketler ----------------------------------------------------

    /** Yeni biri katılınca ya da 10 sn'de bir: host kendi durumunu yollar. */
    fun sendSyncNow() {
        val c = client ?: return
        if (!PartyState.isHost || PartyState.others.isEmpty() || !player.found || !player.isStable) return
        val pos = player.position() ?: return
        val m = JSONObject().put("type", "wt_sync").put("t", pos).put("playing", player.isPlaying)
            .put("sentAt", c.serverNow())
        player.episode()?.let { m.put("ep", it.toJson()) }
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
            player.tick()
            updateLabels()
            PartyState.changed()
            main.postDelayed(this, 1000)
        }
    }

    private fun updateLabels() {
        PartyState.playerFound = player.found
        PartyState.appPkg = player.pkg
        PartyState.appName = if (player.found) player.appName else null
        if (!player.found) {
            PartyState.playerLabel = if (player.hasAccess()) "Bir uygulamada video aç" else "İzin gerekli"
            PartyState.episodeLabel = null
            return
        }
        val st = when (player.state) {
            PlaybackState.STATE_PLAYING -> "Oynuyor"
            PlaybackState.STATE_PAUSED -> "Duraklatıldı"
            PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> "Yükleniyor"
            else -> "Hazır"
        }
        PartyState.playerLabel = "$st · ${player.position()?.let { PlayerController.fmt(it) } ?: "-"}"
        PartyState.episodeLabel = player.episode()?.label
    }

    companion object {
        private const val SEEK_DETECT = 2_500L   // lokal: beklenenden bu kadar sapma = kullanıcı sardı
        private const val SEEK_APPLY = 1_500L    // uzak play/pause: fark bundan büyükse önce sar
        private const val DRIFT_FIX = 2_000L     // host senkronunda düzeltme eşiği
        private const val SUPPRESS_MAX = 6_000L  // uzak komut: oynatıcı hedefe ulaşana kadar en çok bu kadar
        private const val SETTLE_TAIL = 800L
        private const val SEEK_CONFIRM = 800L     // sıçramanın kalıcı olduğunu görmek için bekleme
        private const val ATTACH_GRACE = 2_000L  // yeni medya oturumunda ilk geçişler olay sayılmaz     // hedefe ulaştıktan sonra gelen son geçişler için
        private const val SYNC_EVERY = 10_000L
    }
}
