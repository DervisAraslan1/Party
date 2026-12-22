package com.omega.party

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * Sesli konuşma: mikrofon → Opus (MediaCodec, Android 10+) → röle (ikili WebSocket çerçevesi) → karşıda çöz → çal.
 * Video uygulamasının sesine dokunmaz: ses odağı istenmez, görüşme moduna (MODE_IN_COMMUNICATION) geçilmez;
 * konuşma sesi medya sesi olarak çalar (aynı ses düğmesi, Bluetooth kulaklık yüksek kalitede kalır).
 * Gelen çerçeve: [kimlik uzunluğu (1 bayt)][gönderen kimliği][Opus paketi] (sunucu ekler).
 */
class VoiceEngine(private val sendFrame: (ByteArray) -> Boolean) {

    private val main = Handler(Looper.getMainLooper())

    // --- Gönderme ------------------------------------------------------------------------

    @Volatile private var wantTx = false
    private var txThread: Thread? = null
    /** Mikrofon açılamadıysa (izin yok, cihaz desteklemiyor) ana iş parçacığında çağrılır. */
    var onTxError: ((String) -> Unit)? = null

    fun setTransmit(on: Boolean) {
        wantTx = on
        if (on) startTx()
    }

    @Synchronized private fun startTx() {
        if (txThread?.isAlive == true) return
        txThread = Thread({ txLoop() }, "party-mic").apply { start() }
    }

    private fun txLoop() {
        var rec: AudioRecord? = null
        var enc: MediaCodec? = null
        val fx = mutableListOf<android.media.audiofx.AudioEffect>()
        try {
            val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, FRAME * 2 * 8))
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("mikrofon açılamadı")
            val sid = rec.audioSessionId
            if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sid)?.let { it.enabled = true; fx += it }
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sid)?.let { it.enabled = true; fx += it }
            if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sid)?.let { it.enabled = true; fx += it }

            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            enc.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 1).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME * 2)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            rec.startRecording()

            val buf = ByteArray(FRAME * 2)
            val info = MediaCodec.BufferInfo()
            var pts = 0L
            while (wantTx) {
                var n = 0
                while (n < buf.size) {
                    val r = rec.read(buf, n, buf.size - n)
                    if (r <= 0) throw IllegalStateException("mikrofon okunamadı ($r)")
                    n += r
                }
                val ii = enc.dequeueInputBuffer(10_000)
                if (ii >= 0) {
                    enc.getInputBuffer(ii)!!.apply { clear(); put(buf) }
                    enc.queueInputBuffer(ii, 0, buf.size, pts, 0)
                    pts += FRAME_US
                }
                while (true) {
                    val oi = enc.dequeueOutputBuffer(info, 0)
                    if (oi < 0) break
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        val out = ByteArray(info.size)
                        enc.getOutputBuffer(oi)!!.apply { position(info.offset); get(out) }
                        sendFrame(out)
                    }
                    enc.releaseOutputBuffer(oi, false)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "mikrofon: ${t.message}")
            wantTx = false
            val msg = if (t is SecurityException) "Mikrofon izni yok" else "Mikrofon açılamadı"
            main.post { onTxError?.invoke(msg) }
        } finally {
            try { rec?.stop() } catch (_: Throwable) {}
            rec?.release()
            try { enc?.stop() } catch (_: Throwable) {}
            enc?.release()
            fx.forEach { try { it.release() } catch (_: Throwable) {} }
            synchronized(this) {
                txThread = null
                if (wantTx) startTx()   // kapanırken yeniden açıldıysa
            }
        }
    }

    // --- Alma ----------------------------------------------------------------------------

    private val rx = ConcurrentHashMap<String, Rx>()

    /** SyncClient'in okuma iş parçacığından çağrılır. */
    fun onFrame(data: ByteArray) {
        if (data.isEmpty()) return
        val idLen = data[0].toInt() and 0xFF
        if (data.size <= 1 + idLen) return
        val id = String(data, 1, idLen, Charsets.UTF_8)
        val pkt = data.copyOfRange(1 + idLen, data.size)
        synchronized(rx) {
            val r = rx[id]?.takeIf { it.alive } ?: Rx(id).also { rx[id] = it; it.start() }
            r.push(pkt)
        }
        main.post { ensureWatch() }
    }

    private inner class Rx(val id: String) {
        private val q = LinkedBlockingQueue<ByteArray>(100)
        @Volatile var alive = true
        @Volatile var lastLoud = 0L

        fun push(p: ByteArray) {
            // gecikme birikmesin: 300 ms'den fazlası bekliyorsa eskileri at
            if (q.size > 15) while (q.size > 4) q.poll()
            q.offer(p)
        }

        fun start() = Thread({ loop() }, "party-voice-rx").start()

        private fun loop() {
            var dec: MediaCodec? = null
            var track: AudioTrack? = null
            try {
                dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                dec.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, 1).apply {
                    setByteBuffer("csd-0", opusHead())
                    setByteBuffer("csd-1", leLong(0))
                    setByteBuffer("csd-2", leLong(80_000_000))
                }, null, null, 0)
                dec.start()
                val info = MediaCodec.BufferInfo()
                var pts = 0L
                var pcm = ByteArray(0)
                while (alive) {
                    val p = q.poll(IDLE_SEC, TimeUnit.SECONDS) ?: break   // gönderen sustu: kaynakları bırak
                    if (!alive || p.isEmpty()) break
                    val ii = dec.dequeueInputBuffer(20_000)
                    if (ii >= 0) {
                        dec.getInputBuffer(ii)!!.apply { clear(); put(p) }
                        dec.queueInputBuffer(ii, 0, p.size, pts, 0)
                        pts += FRAME_US
                    }
                    while (true) {
                        val oi = dec.dequeueOutputBuffer(info, 5_000)
                        if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            track?.release()
                            track = makeTrack(dec.outputFormat)
                            continue
                        }
                        if (oi < 0) break
                        if (info.size > 0) {
                            val t = track ?: makeTrack(dec.outputFormat).also { track = it }
                            if (pcm.size < info.size) pcm = ByteArray(info.size)
                            dec.getOutputBuffer(oi)!!.apply { position(info.offset); get(pcm, 0, info.size) }
                            if (rms(pcm, info.size) > LOUD) lastLoud = SystemClock.elapsedRealtime()
                            t.write(pcm, 0, info.size)
                        }
                        dec.releaseOutputBuffer(oi, false)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "ses çalma: ${t.message}")
            } finally {
                alive = false
                synchronized(rx) { if (rx[id] === this) rx.remove(id) }
                try { track?.stop() } catch (_: Throwable) {}
                track?.release()
                try { dec?.stop() } catch (_: Throwable) {}
                dec?.release()
            }
        }

        fun stop() { alive = false; q.clear(); q.offer(ByteArray(0)) }
    }

    private fun makeTrack(f: MediaFormat): AudioTrack {
        val rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val ch = if (f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val min = AudioTrack.getMinBufferSize(rate, ch, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(ch)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(min * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build().also { it.play() }
    }

    // --- Kim konuşuyor (arayüz için, ana iş parçacığı) -------------------------------------

    private var watching = false
    private fun ensureWatch() {
        if (watching) return
        watching = true
        main.post(watch)
    }

    private val watch = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            val ids = rx.values.filter { now - it.lastLoud < TALK_HOLD }.map { it.id }.toSet()
            if (ids != PartyState.talking) { PartyState.talking = ids; PartyState.changed() }
            if (rx.isEmpty() && ids.isEmpty()) { watching = false; return }
            main.postDelayed(this, 250)
        }
    }

    fun stop() {
        wantTx = false
        synchronized(rx) { rx.values.forEach { it.stop() }; rx.clear() }
        main.removeCallbacks(watch); watching = false
        if (PartyState.talking.isNotEmpty()) { PartyState.talking = emptySet(); PartyState.changed() }
    }

    companion object {
        private const val TAG = "PartyVoice"
        const val RATE = 16_000
        private const val FRAME = 320            // 20 ms @ 16 kHz
        private const val FRAME_US = 20_000L
        private const val BITRATE = 24_000
        private const val LOUD = 600.0           // konuşuyor sayılma eşiği (16 bit RMS)
        private const val TALK_HOLD = 600L
        private const val IDLE_SEC = 20L

        /** Opus kodlayıcı/çözücü Android 10'da geldi. */
        val supported get() = Build.VERSION.SDK_INT >= 29

        private fun opusHead(): ByteBuffer = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("OpusHead".toByteArray(Charsets.US_ASCII)); put(1); put(1)
            putShort(0); putInt(RATE); putShort(0); put(0)
            flip()
        }

        private fun leLong(v: Long): ByteBuffer = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).apply { flip() }

        private fun rms(b: ByteArray, n: Int): Double {
            var s = 0.0; var i = 0
            while (i + 1 < n) {
                val v = ((b[i + 1].toInt() shl 8) or (b[i].toInt() and 0xFF)).toShort().toDouble()
                s += v * v; i += 2
            }
            return sqrt(s / (n / 2).coerceAtLeast(1))
        }
    }
}
