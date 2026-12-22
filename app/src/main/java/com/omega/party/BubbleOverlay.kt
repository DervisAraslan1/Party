package com.omega.party

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs

/**
 * Video uygulamasının üstünde yüzen Party baloncuğu: sürüklenir, kenara yapışır, okunmamış sayısı gösterir.
 * Dokununca küçük sohbet paneli açılır. Gelen mesaj, panel kapalıyken baloncuğun yanında 4 sn görünür.
 */
class BubbleOverlay(private val ctx: Context, private val sendChat: (String) -> Unit) {

    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val prefs = ctx.getSharedPreferences("party", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val dp = ctx.resources.displayMetrics.density

    private var bubble: FrameLayout? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var ring: GradientDrawable? = null
    private var badge: TextView? = null

    private var panel: View? = null
    private var panelChat: TextView? = null
    private var panelScroll: ScrollView? = null
    private var panelStatus: TextView? = null
    private var panelInput: EditText? = null
    private var panelShare: TextView? = null
    private var panelMic: TextView? = null

    private var preview: TextView? = null
    private var lastChatSize = 0

    val showing get() = bubble != null
    val panelOpen get() = panel != null

    fun canDraw() = Settings.canDrawOverlays(ctx)

    /** Servis her durum değişiminde çağırır. */
    fun update(wanted: Boolean) {
        if (wanted && canDraw()) {
            if (bubble == null) addBubble()
            refresh()
        } else removeAll()
    }

    fun removeAll() {
        closePanel()
        hidePreview()
        bubble?.let { safeRemove(it) }
        bubble = null
        lastChatSize = PartyState.chat.size
    }

    // --- Baloncuk ----------------------------------------------------------------------

    private fun overlayType() = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

    private fun addBubble() {
        val size = px(58)
        val root = FrameLayout(ctx)
        ring = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#1A1526")) }
        root.background = ring
        root.elevation = px(6).toFloat()
        root.setPadding(px(3), px(3), px(3), px(3))

        val img = ImageView(ctx).apply {
            setImageBitmap(artBitmap())
            scaleType = ImageView.ScaleType.CENTER_CROP
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setOval(0, 0, view.width, view.height)
            }
            clipToOutline = true
        }
        root.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        badge = TextView(ctx).apply {
            textSize = 11f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; minWidth = px(20); setPadding(px(5), 0, px(5), 0)
            background = GradientDrawable().apply { cornerRadius = px(10).toFloat(); setColor(Color.parseColor("#FF2D55")) }
            visibility = View.GONE
        }
        val outer = FrameLayout(ctx).apply { clipChildren = false; clipToPadding = false }
        outer.addView(root, FrameLayout.LayoutParams(size, size).apply { topMargin = px(6); rightMargin = px(6) })
        outer.addView(badge, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, px(20), Gravity.TOP or Gravity.END))

        val lp = WindowManager.LayoutParams(
            size + px(6), size + px(6), overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val (w, h) = screen()
            x = if (prefs.getBoolean("bubbleLeft", false)) 0 else w - width
            y = prefs.getInt("bubbleY", (h * 0.3).toInt()).coerceIn(0, (h - height).coerceAtLeast(0))
        }
        outer.setOnTouchListener(DragTouch())
        bubble = outer
        bubbleParams = lp
        lastChatSize = PartyState.chat.size
        try { wm.addView(outer, lp) } catch (_: Throwable) { bubble = null }
    }

    /** Bas-konuş modunda baloncuğa basılı tutmak = konuşmak (kısa dokunuş paneli açar, sürükleme taşır). */
    private inner class DragTouch : View.OnTouchListener {
        private var downX = 0f; private var downY = 0f
        private var startX = 0; private var startY = 0
        private var moved = false
        private var talking = false
        private val startTalk = Runnable {
            if (moved) return@Runnable
            if (!micAllowed()) return@Runnable
            talking = true
            PartyService.current?.setMic(true)
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            val lp = bubbleParams ?: return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false; talking = false
                    if (PartyService.voiceMode(ctx) == "ptt") main.postDelayed(startTalk, PTT_DELAY)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (talking) return true
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!moved && (abs(dx) > px(8) || abs(dy) > px(8))) { moved = true; hidePreview(); main.removeCallbacks(startTalk) }
                    if (moved) {
                        lp.x = startX + dx.toInt(); lp.y = startY + dy.toInt()
                        try { wm.updateViewLayout(v, lp) } catch (_: Throwable) {}
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(startTalk)
                    when {
                        talking -> { talking = false; PartyService.current?.setMic(false) }
                        e.actionMasked == MotionEvent.ACTION_CANCEL -> {}
                        moved -> snap(v, lp)
                        else -> togglePanel()
                    }
                }
            }
            return true
        }
    }

    /** Mikrofon izni yoksa Party ekranını açar (izin yalnız ekrandan istenebilir). */
    private fun micAllowed(): Boolean {
        if (!VoiceEngine.supported) return false
        if (PartyService.micGranted(ctx)) return true
        try {
            ctx.startActivity(android.content.Intent(ctx, MainActivity::class.java)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {}
        android.widget.Toast.makeText(ctx, "Mikrofon izni: Party'de 🎤 düğmesine bas", android.widget.Toast.LENGTH_LONG).show()
        return false
    }

    private fun snap(v: View, lp: WindowManager.LayoutParams) {
        val (w, h) = screen()
        val left = lp.x + lp.width / 2 < w / 2
        val target = if (left) 0 else w - lp.width
        lp.y = lp.y.coerceIn(0, (h - lp.height).coerceAtLeast(0))
        ValueAnimator.ofInt(lp.x, target).apply {
            duration = 180
            addUpdateListener {
                lp.x = it.animatedValue as Int
                try { wm.updateViewLayout(v, lp) } catch (_: Throwable) {}
            }
            start()
        }
        prefs.edit().putBoolean("bubbleLeft", left).putInt("bubbleY", lp.y).apply()
        if (panelOpen) { closePanel(); main.postDelayed({ openPanel() }, 200) }
    }

    // --- Panel -------------------------------------------------------------------------

    private fun togglePanel() = if (panelOpen) closePanel() else openPanel()

    private fun openPanel() {
        if (bubble == null) return
        hidePreview()
        PartyState.unread = 0
        val (w, h) = screen()
        val landscape = w > h
        val pw = minOf(px(320), w - px(80))

        val root = object : LinearLayout(ctx) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) { closePanel(); return true }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), px(12), px(14), px(12))
            background = GradientDrawable().apply { cornerRadius = px(18).toFloat(); setColor(Color.parseColor("#F21A1526")) }
            elevation = px(8).toFloat()
        }

        val header = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        panelStatus = TextView(ctx).apply { textSize = 12f; setTextColor(Color.parseColor("#C9C1DA")); maxLines = 2 }
        header.addView(panelStatus, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        // 🎤: hep açık modunda aç/kapat, bas-konuş'ta basılı tut
        panelMic = TextView(ctx).apply {
            textSize = 18f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setPadding(px(10), px(4), px(10), px(4))
            setOnTouchListener { v, e ->
                val ptt = PartyService.voiceMode(ctx) == "ptt"
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> if (ptt && micAllowed()) PartyService.current?.setMic(true)
                    MotionEvent.ACTION_UP -> {
                        if (ptt) PartyService.current?.setMic(false)
                        else if (micAllowed()) PartyService.current?.setMic(!PartyState.micOn)
                        v.performClick()
                    }
                    MotionEvent.ACTION_CANCEL -> if (ptt) PartyService.current?.setMic(false)
                }
                true
            }
        }
        if (VoiceEngine.supported) header.addView(panelMic)
        header.addView(TextView(ctx).apply {
            text = "✕"; textSize = 18f; setTextColor(Color.WHITE); setPadding(px(12), px(2), px(2), px(2))
            setOnClickListener { closePanel() }
        })
        root.addView(header)

        // karşı taraf bir dizi/video paylaştıysa: tek dokunuşla o uygulamada aç
        panelShare = TextView(ctx).apply {
            textSize = 14f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            setPadding(px(12), px(10), px(12), px(10))
            background = GradientDrawable().apply {
                cornerRadius = px(12).toFloat()
                colors = intArrayOf(Color.parseColor("#FF2D55"), Color.parseColor("#8B5CF6"))
                orientation = GradientDrawable.Orientation.LEFT_RIGHT
            }
            visibility = View.GONE
            setOnClickListener {
                val s = PartyState.shared ?: return@setOnClickListener
                closePanel()
                try { ctx.startActivity(Platforms.openIntent(ctx, s.url)) } catch (_: Throwable) {}
            }
        }
        root.addView(panelShare, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = px(8) })

        panelChat = TextView(ctx).apply { textSize = 14.5f; setTextColor(Color.WHITE); setLineSpacing(0f, 1.15f) }
        panelScroll = ScrollView(ctx).apply { addView(panelChat) }
        root.addView(panelScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(if (landscape) 120 else 200))
            .apply { topMargin = px(8) })

        val inputRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        panelInput = EditText(ctx).apply {
            hint = "Mesaj yaz"; textSize = 15f; isSingleLine = true
            setTextColor(Color.WHITE); setHintTextColor(Color.parseColor("#9A90AE"))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            // yatayda klavyenin tam ekran yazı alanı kullanılsın (panel klavyenin altında kalmasın)
            imeOptions = if (landscape) EditorInfo.IME_ACTION_SEND else EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(px(12), px(10), px(12), px(10))
            background = GradientDrawable().apply { cornerRadius = px(12).toFloat(); setColor(Color.parseColor("#2A2238")) }
            setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEND) { submit(); true } else false }
        }
        inputRow.addView(panelInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        inputRow.addView(TextView(ctx).apply {
            text = "➤"; textSize = 20f; setTextColor(Color.parseColor("#A78BFA")); setPadding(px(12), px(6), px(4), px(6))
            setOnClickListener { submit() }
        })
        root.addView(inputRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = px(8) })

        val blp = bubbleParams
        val bubbleLeft = blp == null || blp.x + blp.width / 2 < w / 2
        val lp = WindowManager.LayoutParams(
            pw, ViewGroup.LayoutParams.WRAP_CONTENT, overlayType(),
            // odaklanabilir (klavye için) ama dışarıya dokunuş alttaki uygulamaya geçer
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (bubbleLeft) (blp?.width ?: 0) + px(8) else w - pw - (blp?.width ?: 0) - px(8)
            // dikeyde en üstte: klavye alttan açılınca yazı kutusu görünür kalır
            y = if (landscape) px(8) else statusBarHeight() + px(8)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }
        panel = root
        try { wm.addView(root, lp) } catch (_: Throwable) { panel = null; return }
        refresh()
        PartyState.changed()
    }

    private fun closePanel() {
        val p = panel ?: return
        panelInput?.let { ctx.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken, 0) }
        safeRemove(p)
        panel = null; panelChat = null; panelScroll = null; panelStatus = null; panelInput = null; panelShare = null; panelMic = null
    }

    private fun submit() {
        val t = panelInput?.text?.toString() ?: return
        if (t.isBlank()) return
        sendChat(t)
        panelInput?.setText("")
    }

    // --- Durum, önizleme -------------------------------------------------------------------

    fun refresh() {
        val connected = PartyState.conn == Conn.CONNECTED && PartyState.others.isNotEmpty()
        // halka: ben konuşuyorsam kırmızı, karşı konuşuyorsa mavi, yoksa bağlantı rengi
        ring?.setColor(Color.parseColor(when {
            PartyState.micOn -> "#FF2D55"
            PartyState.talking.any { it != PartyState.myId } -> "#38BDF8"
            connected -> "#4ADE80"
            PartyState.conn == Conn.CONNECTING -> "#FBBF24"
            else -> "#1A1526"
        }))
        panelMic?.let { m ->
            m.text = if (PartyState.micOn) "🔴" else "🎤"
            m.background = if (PartyState.micOn) GradientDrawable().apply { cornerRadius = px(14).toFloat(); setColor(Color.parseColor("#55FF2D55")) } else null
        }

        // yeni gelen mesajlar
        val size = PartyState.chat.size
        if (size > lastChatSize) {
            val newest = PartyState.chat.lastOrNull()
            if (newest != null && !newest.mine) {
                if (panelOpen) PartyState.unread = 0
                else { PartyState.unread++; showPreview("${newest.from}: ${newest.text}") }
            }
        }
        lastChatSize = size

        badge?.let {
            it.visibility = if (PartyState.unread > 0 && !panelOpen) View.VISIBLE else View.GONE
            it.text = if (PartyState.unread > 9) "9+" else PartyState.unread.toString()
        }
        panelStatus?.text = "${PartyState.connLabel()}\n${PartyState.voiceLabel().ifEmpty { PartyState.syncLabel }}"
        panelShare?.let { b ->
            val s = PartyState.shared
            b.visibility = if (s == null) View.GONE else View.VISIBLE
            if (s != null) b.text = "▶  ${s.from}: ${s.title}" + (s.episode?.let { " · $it" } ?: "") + "  —  aç" + (Platforms.byUrl(s.url)?.let { " (${it.name})" } ?: "")
        }
        panelChat?.let { c ->
            val text = PartyState.renderChat(40)
            if (c.text.toString() != text.toString()) {
                c.text = text
                panelScroll?.post { panelScroll?.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    private fun showPreview(text: String) {
        val blp = bubbleParams ?: return
        hidePreview()
        val (w, _) = screen()
        val left = blp.x + blp.width / 2 < w / 2
        val tv = TextView(ctx).apply {
            this.text = text; textSize = 14f; setTextColor(Color.WHITE); maxLines = 2; maxWidth = px(260)
            setPadding(px(12), px(8), px(12), px(8))
            background = GradientDrawable().apply { cornerRadius = px(14).toFloat(); setColor(Color.parseColor("#F21A1526")) }
        }
        val lp = WindowManager.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or (if (left) Gravity.START else Gravity.END)
            x = blp.width + px(6)
            y = blp.y + px(12)
        }
        preview = tv
        try { wm.addView(tv, lp) } catch (_: Throwable) { preview = null; return }
        main.postDelayed(hidePreviewTask, 4_000)
    }

    private val hidePreviewTask = Runnable { hidePreview() }

    private fun hidePreview() {
        main.removeCallbacks(hidePreviewTask)
        preview?.let { safeRemove(it) }
        preview = null
    }

    // --- Yardımcılar -------------------------------------------------------------------

    private fun artBitmap(): Bitmap? = try {
        val full = BitmapFactory.decodeResource(ctx.resources, R.drawable.ic_launcher_art)
        // tuvalin ortasındaki asıl görsel (make_icons.py: 432 içinde 296)
        val s = full.width * 296 / 432
        val o = (full.width - s) / 2
        Bitmap.createBitmap(full, o, o, s, s)
    } catch (_: Throwable) { null }

    private fun screen(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = ctx.resources.displayMetrics
            m.widthPixels to m.heightPixels
        }
    }

    private fun statusBarHeight(): Int {
        val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) ctx.resources.getDimensionPixelSize(id) else px(24)
    }

    private fun safeRemove(v: View) { try { wm.removeView(v) } catch (_: Throwable) {} }
    private fun px(v: Int) = (v * dp).toInt()

    companion object {
        private const val PTT_DELAY = 300L
    }
}
