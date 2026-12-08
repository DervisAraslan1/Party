package com.omega.party

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.UUID

/**
 * Tek ekran: kurulum adımları → oda aç / katıl → oda durumu + sohbet.
 * Video Netflix uygulamasında oynar; bu ekran sadece kontrol paneli.
 */
class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private val dp by lazy { resources.displayMetrics.density }

    // Kurulum
    private lateinit var setupCard: LinearLayout
    private lateinit var accessRow: TextView
    private lateinit var accessBtn: Button
    private lateinit var notifRow: TextView
    private lateinit var notifBtn: Button
    private lateinit var netflixRow: TextView

    // Lobi
    private lateinit var lobbyCard: LinearLayout
    private lateinit var nameInput: EditText
    private lateinit var codeInput: EditText

    // Oda
    private lateinit var roomCard: LinearLayout
    private lateinit var roomCode: TextView
    private lateinit var connText: TextView
    private lateinit var peopleText: TextView
    private lateinit var netflixText: TextView
    private lateinit var episodeText: TextView
    private lateinit var syncText: TextView

    // Sohbet
    private lateinit var chatCard: LinearLayout
    private lateinit var chatLog: TextView
    private lateinit var chatInput: EditText
    private lateinit var chatScroll: ScrollView

    private var renderedChat = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("party", MODE_PRIVATE)
        if (PartyState.myId.isEmpty()) {
            PartyState.myId = prefs.getString("clientId", null) ?: UUID.randomUUID().toString().also {
                prefs.edit().putString("clientId", it).apply()
            }
        }
        window.statusBarColor = BG
        window.navigationBarColor = BG
        setContentView(buildUi())
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** party.voidsoft.com.tr/j/KOD bağlantısı (2. adımda) ya da paylaşılan kod. */
    private fun handleIntent(i: Intent?) {
        val code = i?.data?.lastPathSegment?.uppercase()?.takeIf { CODE_RE.matches(it) } ?: return
        if (PartyState.room == null) codeInput.setText(code)
    }

    override fun onResume() {
        super.onResume()
        Notifications.appVisible = true
        Notifications.cancelChat(this)
        PartyState.addListener(render)
        render()
    }

    override fun onPause() {
        Notifications.appVisible = false
        PartyState.removeListener(render)
        super.onPause()
    }

    // --- Eylemler ----------------------------------------------------------------------

    private fun myName(): String? {
        val n = nameInput.text.toString().trim()
        if (n.isEmpty()) { toast("Önce adını yaz"); nameInput.requestFocus(); return null }
        prefs.edit().putString("name", n).apply()
        return n
    }

    private fun ready(): Boolean {
        if (!NetflixController.hasAccess(this)) { toast("Önce 1. adım: Netflix erişim izni"); return false }
        return true
    }

    private fun createRoom() {
        val name = myName() ?: return
        if (!ready()) return
        val code = (1..6).map { CODE_CHARS.random() }.joinToString("")
        PartyService.join(this, code, name)
        render()
    }

    private fun joinRoom() {
        val name = myName() ?: return
        if (!ready()) return
        val code = codeInput.text.toString().trim().uppercase()
        if (!CODE_RE.matches(code)) { toast("Kod 6 harf/rakam olmalı"); return }
        PartyService.join(this, code, name)
        render()
    }

    private fun invite() {
        val code = PartyState.room ?: return
        val text = "Party'de birlikte izleyelim 🍿\nOda kodu: $code\n(Party'yi aç → Katıl → kodu yaz)"
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text), "Davet gönder"))
    }

    private fun openNetflix() {
        val i = packageManager.getLaunchIntentForPackage(NetflixController.NETFLIX_PKG)
        if (i == null) toast("Netflix uygulaması kurulu değil") else startActivity(i)
    }

    private fun openAccessSettings() {
        toast("Listede Party'yi aç")
        try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } catch (_: Throwable) {}
    }

    private fun sendChat() {
        val t = chatInput.text.toString()
        if (t.isBlank()) return
        val svc = PartyService.current
        if (svc == null) { toast("Odada değilsin"); return }
        svc.sendChat(t)
        chatInput.setText("")
    }

    // --- Çizim ---------------------------------------------------------------------

    private val render: () -> Unit = render@{
        if (!::setupCard.isInitialized) return@render
        val access = NetflixController.hasAccess(this)
        val notif = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val netflixInstalled = packageManager.getLaunchIntentForPackage(NetflixController.NETFLIX_PKG) != null

        accessRow.text = (if (access) "✓ " else "1. ") + "Netflix'i okuma izni (bildirim erişimi)"
        accessBtn.visibility = if (access) View.GONE else View.VISIBLE
        notifRow.text = (if (notif) "✓ " else "2. ") + "Bildirim izni (sohbet ve bölüm uyarıları)"
        notifBtn.visibility = if (notif) View.GONE else View.VISIBLE
        netflixRow.text = if (netflixInstalled) "✓ Netflix uygulaması kurulu" else "✗ Netflix uygulaması kurulu değil"
        setupCard.visibility = if (access && notif && netflixInstalled) View.GONE else View.VISIBLE

        val inRoom = PartyState.room != null
        lobbyCard.visibility = if (inRoom) View.GONE else View.VISIBLE
        roomCard.visibility = if (inRoom) View.VISIBLE else View.GONE
        chatCard.visibility = if (inRoom) View.VISIBLE else View.GONE
        if (!inRoom) return@render

        roomCode.text = PartyState.room
        connText.text = when (PartyState.conn) {
            Conn.CONNECTED -> "● Bağlı" + if (PartyState.rttMs >= 0) "  ·  ${PartyState.rttMs} ms" else ""
            Conn.CONNECTING -> "○ Bağlanıyor…"
            Conn.OFF -> "○ Bağlı değil"
        }
        connText.setTextColor(if (PartyState.conn == Conn.CONNECTED) GREEN else AMBER)
        val people = PartyState.peers.map { p ->
            (if (p.id == PartyState.myId) "Sen" else p.name) + if (p.id == PartyState.hostId) " (yönetici)" else ""
        }
        peopleText.text = if (PartyState.others.isEmpty()) "Sen — arkadaşını bekliyorsun" else people.joinToString(", ")
        netflixText.text = PartyState.netflixLabel
        episodeText.text = PartyState.episodeLabel ?: ""
        episodeText.visibility = if (PartyState.episodeLabel == null) View.GONE else View.VISIBLE
        syncText.text = PartyState.syncLabel

        if (renderedChat != PartyState.chat.size || PartyState.chat.isEmpty()) {
            renderedChat = PartyState.chat.size
            chatLog.text = if (PartyState.chat.isEmpty()) "Henüz mesaj yok"
            else PartyState.chat.takeLast(60).joinToString("\n") { "${it.from}: ${it.text}" }
            chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun buildUi(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(28), px(20), px(28))
        }

        col.addView(TextView(this).apply {
            text = "Party"
            textSize = 34f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        col.addView(TextView(this).apply {
            text = "Netflix'i birlikte, aynı anda izleyin"
            textSize = 15f
            setTextColor(MUTED)
            setPadding(0, px(2), 0, px(18))
        })

        // Kurulum
        setupCard = card(col, "Kurulum")
        accessRow = row(setupCard, "")
        accessBtn = button(setupCard, "İzni ver", primary = false) { openAccessSettings() }
        hint(setupCard, "Ayarlarda Party'yi aç. \"Kısıtlı ayar\" uyarısı çıkarsa: Ayarlar → Uygulamalar → Party → " +
            "sağ üstte ⋮ → Kısıtlı ayarlara izin ver, sonra tekrar dene. Party yalnızca Netflix'in oynatma " +
            "durumunu okur; bildirimlerini okumaz.")
        notifRow = row(setupCard, "")
        notifBtn = button(setupCard, "Bildirime izin ver", primary = false) {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        netflixRow = row(setupCard, "")

        // Lobi
        lobbyCard = card(col, "Oda")
        nameInput = input(lobbyCard, "Adın", prefs.getString("name", "") ?: "")
        nameInput.filters = arrayOf(InputFilter.LengthFilter(24))
        button(lobbyCard, "Oda aç", primary = true) { createRoom() }
        lobbyCard.addView(TextView(this).apply {
            text = "ya da bir odaya katıl"
            setTextColor(MUTED); textSize = 13f; gravity = Gravity.CENTER
            setPadding(0, px(14), 0, px(4))
        })
        codeInput = input(lobbyCard, "Oda kodu (6 hane)", "")
        codeInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        codeInput.filters = arrayOf(InputFilter.LengthFilter(6), InputFilter.AllCaps())
        button(lobbyCard, "Katıl", primary = false) { joinRoom() }

        // Oda
        roomCard = card(col, "Oda kodu")
        roomCode = TextView(this).apply {
            textSize = 38f; typeface = Typeface.MONOSPACE; setTextColor(Color.WHITE)
            letterSpacing = 0.15f; setTextIsSelectable(true)
        }
        roomCard.addView(roomCode)
        connText = row(roomCard, "")
        peopleText = labeled(roomCard, "Kişiler")
        netflixText = labeled(roomCard, "Netflix")
        episodeText = row(roomCard, "").apply { setTextColor(MUTED); textSize = 13f }
        syncText = labeled(roomCard, "Son olay")
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        roomCard.addView(actions, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = px(10) })
        button(actions, "Netflix'i aç", primary = true, weight = 1f) { openNetflix() }
        button(actions, "Davet et", primary = false, weight = 1f) { invite() }
        button(roomCard, "Odadan ayrıl", primary = false) { PartyService.leave(this) }
        hint(roomCard, "Netflix'te aynı bölümü açın. Biriniz oynatınca, duraklatınca ya da sarınca diğerinde de olur.")

        // Sohbet
        chatCard = card(col, "Sohbet")
        chatLog = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f; setLineSpacing(0f, 1.2f) }
        chatScroll = ScrollView(this).apply { addView(chatLog) }
        chatCard.addView(chatScroll, LinearLayout.LayoutParams(MATCH, px(180)))
        val chatRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        chatCard.addView(chatRow, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = px(8) })
        chatInput = input(chatRow, "Mesaj yaz", "", weight = 1f).apply {
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEND) { sendChat(); true } else false }
        }
        button(chatRow, "Gönder", primary = true) { sendChat() }

        return ScrollView(this).apply {
            setBackgroundColor(BG)
            isFillViewport = true
            addView(col)
        }
    }

    // --- Görünüm yardımcıları -----------------------------------------------------------

    private fun card(parent: LinearLayout, title: String): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(18), px(16), px(18), px(18))
            background = GradientDrawable().apply { cornerRadius = px(18).toFloat(); setColor(CARD) }
        }
        c.addView(TextView(this).apply {
            text = title.uppercase(); textSize = 12f; letterSpacing = 0.1f
            setTextColor(ACCENT); typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, px(10))
        })
        parent.addView(c, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = px(14) })
        return c
    }

    private fun row(parent: LinearLayout, text: String) = TextView(this).apply {
        this.text = text; textSize = 15f; setTextColor(Color.WHITE)
        setPadding(0, px(6), 0, px(4))
        parent.addView(this)
    }

    private fun labeled(parent: LinearLayout, label: String): TextView {
        parent.addView(TextView(this).apply {
            text = label; textSize = 12f; setTextColor(MUTED); setPadding(0, px(10), 0, 0)
        })
        return row(parent, "").apply { setPadding(0, px(1), 0, 0) }
    }

    private fun hint(parent: LinearLayout, text: String) = TextView(this).apply {
        this.text = text; textSize = 12.5f; setTextColor(MUTED); setLineSpacing(0f, 1.15f)
        setPadding(0, px(6), 0, px(8))
        parent.addView(this)
    }

    private fun input(parent: LinearLayout, hint: String, value: String, weight: Float = 0f) = EditText(this).apply {
        this.hint = hint; setText(value); textSize = 16f
        setTextColor(Color.WHITE); setHintTextColor(MUTED); isSingleLine = true
        setPadding(px(14), px(12), px(14), px(12))
        background = GradientDrawable().apply { cornerRadius = px(12).toFloat(); setColor(FIELD) }
        val lp = if (weight > 0) LinearLayout.LayoutParams(0, WRAP, weight).apply { rightMargin = px(8) }
        else LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = px(6); bottomMargin = px(6) }
        parent.addView(this, lp)
    }

    private fun button(parent: LinearLayout, label: String, primary: Boolean, weight: Float = 0f, onClick: () -> Unit) =
        Button(this).apply {
            text = label; isAllCaps = false; textSize = 15f; typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            stateListAnimator = null
            background = GradientDrawable().apply {
                cornerRadius = px(14).toFloat()
                if (primary) {
                    colors = intArrayOf(PINK, ACCENT)
                    orientation = GradientDrawable.Orientation.LEFT_RIGHT
                } else setColor(FIELD)
            }
            setOnClickListener { onClick() }
            val lp = if (weight > 0) LinearLayout.LayoutParams(0, px(50), weight).apply { marginEnd = px(8) }
            else LinearLayout.LayoutParams(if (parent.orientation == LinearLayout.HORIZONTAL) WRAP else MATCH, px(50))
                .apply { topMargin = px(6) }
            parent.addView(this, lp)
        }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun px(v: Int) = (v * dp).toInt()

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private const val CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private val CODE_RE = Regex("^[A-Z0-9]{6}$")

        private val BG = Color.parseColor("#0E0B16")
        private val CARD = Color.parseColor("#1A1526")
        private val FIELD = Color.parseColor("#2A2238")
        private val MUTED = Color.parseColor("#9A90AE")
        private val ACCENT = Color.parseColor("#8B5CF6")
        private val PINK = Color.parseColor("#FF2D55")
        private val GREEN = Color.parseColor("#4ADE80")
        private val AMBER = Color.parseColor("#FBBF24")
    }
}
