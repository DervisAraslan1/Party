package com.omega.party

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Röleye tek WebSocket bağlantısı: otomatik yeniden bağlanma + sunucu saatiyle eşitleme (ping/pong).
 * Gelen her mesaj ana iş parçacığında [onMessage]'a verilir.
 */
class SyncClient(
    private val room: String,
    private val clientId: String,
    private val name: String,
    private val onMessage: (JSONObject) -> Unit,
    /** İkili çerçeveler (ses): okuma iş parçacığında, beklemeden. */
    private val onBinary: (ByteArray) -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    private var ws: WebSocket? = null
    private var active = false
    private var attempt = 0

    /** Saat eşitleme örnekleri: (rtt, offset). En düşük gecikmeli örnek en güvenilir. */
    private val samples = ArrayDeque<Pair<Long, Long>>()
    private var offset = 0L

    /** Sunucu saatine göre "şimdi" (ms). Cihaz saatleri farklı olsa da iki tarafta aynı ölçek. */
    fun serverNow(): Long = System.currentTimeMillis() + offset

    fun start() {
        active = true
        connect()
    }

    fun stop() {
        active = false
        main.removeCallbacksAndMessages(null)
        ws?.close(1000, "bye")
        ws = null
        http.dispatcher.executorService.shutdown()
    }

    fun send(obj: JSONObject): Boolean = ws?.send(obj.toString()) ?: false

    /** Ses çerçevesi. Gönderim kuyruğu birikmişse (zayıf bağlantı) atılır: gecikme büyümesin. */
    fun sendBinary(b: ByteArray): Boolean {
        val w = ws ?: return false
        if (w.queueSize() > 16_000) return false
        return w.send(b.toByteString())
    }

    private fun connect() {
        if (!active) return
        PartyState.conn = Conn.CONNECTING
        PartyState.changed()
        val req = Request.Builder().url(URL).build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                main.post {
                    attempt = 0
                    webSocket.send(JSONObject().put("type", "hello").put("room", room)
                        .put("clientId", clientId).put("name", name).toString())
                    samples.clear()
                    ping(); main.postDelayed({ ping() }, 400); main.postDelayed({ ping() }, 900)
                    schedulePing()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = try { JSONObject(text) } catch (_: Throwable) { return }
                main.post {
                    if (m.optString("type") == "pong") onPong(m) else onMessage(m)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket === ws) onBinary(bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post { dropped(webSocket) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "bağlantı hatası: ${t.message}")
                main.post { dropped(webSocket) }
            }
        })
    }

    private fun dropped(socket: WebSocket) {
        if (socket !== ws) return
        ws = null
        if (!active) return
        PartyState.conn = Conn.CONNECTING
        PartyState.changed()
        val delay = (1000L shl attempt.coerceAtMost(4)).coerceAtMost(15_000L)
        attempt++
        main.postDelayed({ connect() }, delay)
    }

    private fun ping() {
        ws?.send(JSONObject().put("type", "ping").put("c", System.currentTimeMillis()).toString())
    }

    private val pingTask = object : Runnable {
        override fun run() {
            ping()
            main.postDelayed(this, 15_000)
        }
    }

    private fun schedulePing() {
        main.removeCallbacks(pingTask)
        main.postDelayed(pingTask, 15_000)
    }

    private fun onPong(m: JSONObject) {
        val now = System.currentTimeMillis()
        val c = m.optLong("c"); val s = m.optLong("s")
        val rtt = now - c
        if (rtt < 0 || rtt > 10_000) return
        samples.addLast(rtt to (s + rtt / 2 - now))
        while (samples.size > 8) samples.removeFirst()
        val best = samples.minBy { it.first }
        offset = best.second
        PartyState.clockOffsetMs = offset
        PartyState.rttMs = best.first
        PartyState.changed()
    }

    companion object {
        private const val TAG = "PartySync"
        const val URL = "wss://party.voidsoft.com.tr/ws"
    }
}
