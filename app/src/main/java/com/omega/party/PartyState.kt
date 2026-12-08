package com.omega.party

import android.os.Handler
import android.os.Looper

enum class Conn { OFF, CONNECTING, CONNECTED }

data class Peer(val id: String, val name: String)

data class ChatLine(val from: String, val text: String, val mine: Boolean, val time: Long = System.currentTimeMillis())

/**
 * Uygulama genelinde paylaşılan durum (servis yazar, ekran okur). Tüm değişiklikler ana iş parçacığında.
 */
object PartyState {
    var room: String? = null
    var myId: String = ""
    var myName: String = ""
    var conn: Conn = Conn.OFF
    var hostId: String? = null
    var peers: List<Peer> = emptyList()

    /** Netflix uygulaması: oturum var mı, durum metni, bölüm etiketi. */
    var netflixFound = false
    var netflixLabel: String = "Netflix'te bir bölüm aç"
    var episodeLabel: String? = null

    /** Son senkron olayı ("Ali duraklattı", "kayma düzeltildi 2,4 sn" …). */
    var syncLabel: String = "-"
    var clockOffsetMs: Long = 0
    var rttMs: Long = -1

    val chat = ArrayDeque<ChatLine>()

    val isHost get() = hostId != null && hostId == myId
    val others get() = peers.filter { it.id != myId }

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

    fun reset() {
        room = null; conn = Conn.OFF; hostId = null; peers = emptyList()
        syncLabel = "-"; rttMs = -1; chat.clear()
        changed()
    }
}
