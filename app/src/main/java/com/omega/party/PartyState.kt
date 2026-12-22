package com.omega.party

import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan

enum class Conn { OFF, CONNECTING, CONNECTED }

data class Peer(val id: String, val name: String)

/** Yayın uygulamasından paylaşılan dizi/film/video: karşı tarafta "Aç" ile o uygulamada açılır. */
data class SharedTitle(val from: String, val title: String, val url: String, val episode: String?)

/** Odada açık YouTube videosu: izleme sayfası Chrome'da açılır, kontrol [ownerName]'de. */
data class YtVideo(val videoId: String, val title: String?, val ownerId: String, val ownerName: String)

data class ChatLine(val from: String, val text: String, val mine: Boolean, val time: Long = System.currentTimeMillis())

/**
 * Uygulama genelinde paylaşılan durum (servis yazar, ekran okur). Tüm değişiklikler ana iş parçacığında.
 */
object PartyState {
    var room: String? = null
    var myId: String = ""
    var myName: String = ""
    var conn: Conn = Conn.OFF
    /** Bu oturumda en az bir kez bağlandı mı (kopma ile ilk bağlanmayı ayırmak için). */
    var wasConnected = false
    var hostId: String? = null
    var peers: List<Peer> = emptyList()

    /** İzlenen video uygulaması: oturum var mı, hangi uygulama, durum metni, bölüm etiketi. */
    var playerFound = false
    var appPkg: String? = null
    var appName: String? = null
    var playerLabel: String = "Bir uygulamada video aç"
    var episodeLabel: String? = null

    /** Son senkron olayı ("Ali duraklattı", "kayma düzeltildi 2,4 sn" …). */
    var syncLabel: String = "-"
    var clockOffsetMs: Long = 0
    var rttMs: Long = -1

    val chat = ArrayDeque<ChatLine>()
    /** Baloncuk paneli kapalıyken gelen mesaj sayısı. */
    var unread = 0
    /** Sesli konuşma: benim mikrofonum açık mı (bas-konuş'ta: basılı mı), şu an konuşanlar (kimlik), mikrofonu açık olanlar. */
    var micOn = false
    var talking: Set<String> = emptySet()
    var micPeers: Set<String> = emptySet()

    fun nameOf(id: String) = peers.firstOrNull { it.id == id }?.name ?: "?"

    /** "Ali konuşuyor" / "🎤 Ali" / boş. */
    fun voiceLabel(): String {
        val t = talking.filter { it != myId }
        if (t.isNotEmpty()) return "🔊 " + t.joinToString { nameOf(it) } + " konuşuyor"
        val m = micPeers.filter { it != myId && peers.any { p -> p.id == it } }
        return if (m.isEmpty()) "" else "🎤 " + m.joinToString { nameOf(it) } + " mikrofonu açık"
    }

    /** Son paylaşılan başlık (karşıdan gelen). */
    var shared: SharedTitle? = null
    /** Odadaki YouTube videosu (yoksa null). */
    var yt: YtVideo? = null

    val isHost get() = hostId != null && hostId == myId
    val others get() = peers.filter { it.id != myId }

    /** "ID:w" (aynı kişinin tarayıcı sayfası) → "ID" */
    fun person(id: String) = id.substringBefore(':')

    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()

    fun addListener(l: () -> Unit) { listeners += l }
    fun removeListener(l: () -> Unit) { listeners -= l }

    fun changed() {
        if (Looper.myLooper() == Looper.getMainLooper()) listeners.toList().forEach { it() }
        else main.post { listeners.toList().forEach { it() } }
    }

    fun addChat(line: ChatLine) {
        chat.addLast(line)
        while (chat.size > 200) chat.removeFirst()
        changed()
    }

    fun connLabel(): String = when (conn) {
        Conn.CONNECTED -> if (others.isEmpty()) "Bağlı · arkadaşını bekliyor" else "Bağlı · ${others.joinToString { it.name }}"
        Conn.CONNECTING -> if (wasConnected) "Bağlantı koptu · yeniden bağlanıyor…" else "Bağlanıyor…"
        Conn.OFF -> "Bağlı değil"
    }

    /** Sohbeti renkli metne çevirir: ad kalın ve renkli, mesaj beyaz. Ekran ve baloncuk ortak kullanır. */
    fun renderChat(max: Int = 60): CharSequence {
        if (chat.isEmpty()) return "Henüz mesaj yok"
        val sb = SpannableStringBuilder()
        chat.takeLast(max).forEachIndexed { i, l ->
            if (i > 0) sb.append('\n')
            val start = sb.length
            sb.append(l.from).append("  ")
            sb.setSpan(ForegroundColorSpan(if (l.mine) MINE else THEIRS), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append(l.text)
        }
        return sb
    }

    private val MINE = Color.parseColor("#A78BFA")
    private val THEIRS = Color.parseColor("#FF7A93")

    fun reset() {
        room = null; conn = Conn.OFF; wasConnected = false; hostId = null; peers = emptyList()
        syncLabel = "-"; rttMs = -1; chat.clear(); unread = 0; shared = null; yt = null
        micOn = false; talking = emptySet(); micPeers = emptySet()
        changed()
    }
}
