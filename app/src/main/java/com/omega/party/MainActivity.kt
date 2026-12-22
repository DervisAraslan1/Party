package com.omega.party

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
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
 * Video kendi uygulamasında (Netflix, YouTube, TV+ …) oynar; bu ekran sadece kontrol paneli.
 * Geniş ekranda (tablet, yatay) oda bilgisi solda, sohbet sağda.
 */
class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private val dp by lazy { resources.displayMetrics.density }
    private val wide by lazy { resources.configuration.screenWidthDp >= 640 }

    // Kurulum
    private lateinit var setupCard: LinearLayout
    private lateinit var accessRow: TextView
    private lateinit var accessBtn: Button
    private lateinit var notifRow: TextView
    private lateinit var notifBtn: Button
    private lateinit var overlayRow: TextView
    private lateinit var overlayBtn: Button
    private lateinit var appsRow: TextView

    // Lobi
    private lateinit var lobbyCard: LinearLayout
    private lateinit var nameInput: EditText
    private lateinit var codeInput: EditText
    private lateinit var lastRoomBtn: Button

    // Oda
    private lateinit var roomCard: LinearLayout
    private lateinit var roomCode: TextView
    private lateinit var connText: TextView
    private lateinit var peopleText: TextView
    private lateinit var playerText: TextView
    private lateinit var episodeText: TextView
    private lateinit var syncText: TextView
    private lateinit var bubbleBtn: Button
    private lateinit var shareBtn: Button

    // Sesli konuşma
    private lateinit var voiceCard: LinearLayout
    private lateinit var micBtn: Button
    private lateinit var modeBtn: Button
    private lateinit var voiceText: TextView
    // YouTube
    private lateinit var ytText: TextView
    private lateinit var ytJoinBtn: Button
    private lateinit var ytInput: EditText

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
        val ui = buildUi()
        // Android 15+ uygulamayı kenardan kenara çizer: durum çubuğu, gezinme çubuğu ve klavye kadar boşluk bırak
        if (Build.VERSION.SDK_INT >= 30) {
            ui.setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime())
                v.setPadding(b.left, b.top, b.right, b.bottom)
                insets
            }
        } else ui.fitsSystemWindows = true
        setContentView(ui)
        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** Davet bağlantısı: https://party.voidsoft.com.tr/j/KOD ya da party://join/KOD */
    private fun handleIntent(i: Intent?) {
        val code = i?.data?.lastPathSegment?.uppercase()?.takeIf { CODE_RE.matches(it) } ?: return
        i.data = null
        val current = PartyState.room
        when {
            current == code -> toast("Zaten bu odadasın")
            current != null -> AlertDialog.Builder(this)
                .setTitle("$code odasına geçilsin mi?")
                .setMessage("Şu an $current odasındasın.")
                .setPositiveButton("Geç") { _, _ -> joinCode(code) }
                .setNegativeButton("Vazgeç", null)
                .show()
            else -> joinCode(code)
        }
    }

    /** Ad ve izin hazırsa doğrudan katılır; değilse kodu doldurup eksik adımı gösterir. */
    private fun joinCode(code: String) {
        codeInput.setText(code)
        val name = nameInput.text.toString().trim()
        if (name.isEmpty()) { toast("Adını yaz, sonra Katıl'a bas"); nameInput.requestFocus(); return }
        PartyState.myName = name
        ready()
        PartyService.join(this, code, name)
        render()
    }

    override fun onResume() {
        super.onResume()
        Notifications.appVisible = true
        Notifications.cancelChat(this)
        PartyState.unread = 0
        PartyState.addListener(render)
        PartyState.changed()   // servis baloncuğu gizlesin
        PartyService.current?.ensureMicForeground()
        render()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_MIC) return
        if (PartyService.micGranted(this)) {
            PartyService.current?.ensureMicForeground()
            if (PartyService.voiceMode(this) == "open") PartyService.current?.setMic(true)
            else toast("Hazır: konuşmak için düğmeye basılı tut")
        } else toast("Mikrofon izni verilmedi")
        render()
    }

    /** Mikrofon izni yoksa ister; varsa true. */
    private fun micReady(): Boolean {
        if (!VoiceEngine.supported) { toast("Sesli konuşma Android 10 ve üstünde çalışır"); return false }
        if (PartyService.micGranted(this)) return true
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        return false
    }

    private fun toggleVoiceMode() {
        val next = if (PartyService.voiceMode(this) == "open") "ptt" else "open"
        prefs.edit().putString("voiceMode", next).apply()
        PartyService.current?.setMic(false)
        render()
    }

    override fun onPause() {
        Notifications.appVisible = false
        PartyState.removeListener(render)
        PartyState.changed()   // servis baloncuğu göstersin
        super.onPause()
    }

    // --- Eylemler ----------------------------------------------------------------------

    private fun myName(): String? {
        val n = nameInput.text.toString().trim()
        if (n.isEmpty()) { toast("Önce adını yaz"); nameInput.requestFocus(); return null }
        prefs.edit().putString("name", n).apply()
        return n
    }

    /** Netflix senkronu için izin gerekir; YouTube için gerekmez, o yüzden yalnızca hatırlatır. */
    private fun ready(): Boolean {
        if (!PlayerController.hasAccess(this)) toast("Netflix senkronu için kurulumdaki 1. adımı da tamamla")
        return true
    }

    private fun createRoom() {
        val name = myName() ?: return
        if (!ready()) return
        val code = (1..6).map { CODE_CHARS.random() }.joinToString("")
        PartyService.join(this, code, name)
        render()
    }

    private fun joinRoom(code: String = codeInput.text.toString().trim().uppercase()) {
        val name = myName() ?: return
        if (!ready()) return
        if (!CODE_RE.matches(code)) { toast("Kod 6 harf/rakam olmalı"); return }
        PartyService.join(this, code, name)
        render()
    }

    private fun invite() {
        val code = PartyState.room ?: return
        val text = "Party'de birlikte izleyelim 🍿\nhttps://party.voidsoft.com.tr/j/$code\n(Oda kodu: $code)"
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text), "Davet gönder"))
    }

    /** Kurulu bilinen yayın uygulamaları (ad, paket). */
    private fun installedApps(): List<Pair<String, String>> = Platforms.known.mapNotNull { p ->
        p.pkgs.firstOrNull { packageManager.getLaunchIntentForPackage(it) != null }?.let { (if (p.noSync) "${p.name} (senkron yok)" else p.name) to it }
    }

    /** İzlenen uygulamaya dön; yoksa kurulu yayın uygulamalarından seçtir. */
    private fun openPlayer() {
        PartyState.appPkg?.let { pkg ->
            packageManager.getLaunchIntentForPackage(pkg)?.let { startActivity(it); return }
        }
        val apps = installedApps()
        when (apps.size) {
            0 -> toast("Bilinen bir yayın uygulaması bulunamadı; istediğin uygulamada videoyu aç")
            1 -> packageManager.getLaunchIntentForPackage(apps[0].second)?.let { startActivity(it) }
            else -> AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Hangi uygulama?")
                .setItems(apps.map { it.first }.toTypedArray()) { _, i ->
                    packageManager.getLaunchIntentForPackage(apps[i].second)?.let { startActivity(it) }
                }
                .show()
        }
    }

    /** Yapıştırılan YouTube linkini odada açar ve izleme sayfasını Chrome'da açar (kontrol sende). */
    private fun openYoutube() {
        val id = YouTube.videoId(ytInput.text.toString())
        if (id == null) { toast("YouTube video linki bulunamadı"); return }
        val svc = PartyService.current
        val room = PartyState.room
        if (svc == null || room == null) { toast("Odada değilsin"); return }
        if (!svc.sendYoutube(id)) { toast("Gönderilemedi, bağlantı yok"); return }
        ytInput.setText("")
        if (!YouTube.openPlayer(this, room)) toast("Tarayıcı bulunamadı")
    }

    private fun joinYoutube() {
        val room = PartyState.room ?: return
        if (!YouTube.openPlayer(this, room)) toast("Tarayıcı bulunamadı")
    }

    private fun openNetflix() {
        val i = packageManager.getLaunchIntentForPackage(Platforms.NETFLIX.pkgs.first())
        if (i == null) toast("Netflix uygulaması kurulu değil") else startActivity(i)
    }

    private fun openAccessSettings() {
        toast("Listede Party'yi aç")
        try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } catch (_: Throwable) {}
    }

    private fun openOverlaySettings() {
        toast("Party'ye izin ver")
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        } catch (_: Throwable) {}
    }

    private fun toggleBubble() {
        if (!Settings.canDrawOverlays(this)) { openOverlaySettings(); return }
        prefs.edit().putBoolean("bubble", !PartyService.bubbleEnabled(this)).apply()
        render()
    }

    /** Bir uygulamada video oynarken: tüm medya oturumlarının verdiği alanlar (yeni uygulama çalışır mı diye). */
    private fun showDump() {
        val text = PlayerController.dump(this)
        val tv = TextView(this).apply {
            this.text = text; textSize = 12f; setTextColor(Color.WHITE); typeface = Typeface.MONOSPACE
            setTextIsSelectable(true); setPadding(px(18), px(12), px(18), px(12))
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Oynatıcı verisi")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Kopyala") { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("Oynatıcı verisi", text))
                toast("Kopyalandı")
            }
            .setNegativeButton("Kapat", null)
            .show()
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
        val access = PlayerController.hasAccess(this)
        val notif = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val overlay = Settings.canDrawOverlays(this)
        val apps = installedApps()

        accessRow.text = (if (access) "✓ " else "1. ") + "Oynatıcıyı okuma izni (bildirim erişimi)"
        accessBtn.visibility = if (access) View.GONE else View.VISIBLE
        notifRow.text = (if (notif) "✓ " else "2. ") + "Bildirim izni (sohbet ve bölüm uyarıları)"
        notifBtn.visibility = if (notif) View.GONE else View.VISIBLE
        overlayRow.text = (if (overlay) "✓ " else "3. ") + "Video üstünde sohbet baloncuğu (isteğe bağlı)"
        overlayBtn.visibility = if (overlay) View.GONE else View.VISIBLE
        appsRow.text = if (apps.isNotEmpty()) "✓ Kurulu: ${apps.joinToString { it.first }}"
            else "Bilinen yayın uygulaması yok — başka bir uygulamayla da denenebilir"
        setupCard.visibility = if (access && notif && overlay) View.GONE else View.VISIBLE

        val inRoom = PartyState.room != null
        lobbyCard.visibility = if (inRoom) View.GONE else View.VISIBLE
        roomCard.visibility = if (inRoom) View.VISIBLE else View.GONE
        chatCard.visibility = if (inRoom) View.VISIBLE else View.GONE
        voiceCard.visibility = if (inRoom) View.VISIBLE else View.GONE

        if (!inRoom) {
            val last = prefs.getString("lastRoom", null)
            lastRoomBtn.visibility = if (last != null) View.VISIBLE else View.GONE
            lastRoomBtn.text = "Son odaya dön · $last"
            return@render
        }

        roomCode.text = PartyState.room
        connText.text = when (PartyState.conn) {
            Conn.CONNECTED -> "● Bağlı" + if (PartyState.rttMs >= 0) "  ·  ${PartyState.rttMs} ms" else ""
            Conn.CONNECTING -> if (PartyState.wasConnected) "○ Bağlantı koptu · yeniden bağlanıyor…" else "○ Bağlanıyor…"
            Conn.OFF -> "○ Bağlı değil"
        }
        connText.setTextColor(if (PartyState.conn == Conn.CONNECTED) GREEN else AMBER)
        val people = PartyState.peers.map { p ->
            (if (p.id == PartyState.myId) "Sen" else p.name) + if (p.id == PartyState.hostId) " (yönetici)" else ""
        }
        peopleText.text = if (PartyState.others.isEmpty()) "Sen — arkadaşını bekliyorsun" else people.joinToString(", ")
        playerText.text = PartyState.appName?.let { "$it · ${PartyState.playerLabel}" } ?: PartyState.playerLabel
        episodeText.text = PartyState.episodeLabel ?: ""
        episodeText.visibility = if (PartyState.episodeLabel == null) View.GONE else View.VISIBLE
        syncText.text = PartyState.syncLabel
        val s = PartyState.shared
        shareBtn.visibility = if (s == null) View.GONE else View.VISIBLE
        if (s != null) shareBtn.text = "▶ ${s.from}: ${s.title}" + (s.episode?.let { " · $it" } ?: "")
        val ptt = PartyService.voiceMode(this) == "ptt"
        micBtn.text = when {
            !VoiceEngine.supported -> "Sesli konuşma için Android 10+ gerekli"
            ptt && PartyState.micOn -> "🔴 Konuşuyorsun… (bırakınca kapanır)"
            ptt -> "🎤 Basılı tut, konuş"
            PartyState.micOn -> "🔴 Mikrofon açık · kapat"
            else -> "🎤 Mikrofonu aç"
        }
        modeBtn.text = if (ptt) "Mod: bas-konuş  ·  hep açık'a geç" else "Mod: hep açık  ·  bas-konuş'a geç"
        voiceText.text = PartyState.voiceLabel().ifEmpty { if (PartyState.micOn) "Seni duyuyorlar" else "Kimse konuşmuyor" }
        val yt = PartyState.yt
        ytText.text = when {
            yt == null -> "Henüz video yok. Linki yapıştırıp Aç'a bas, odadakilere Katıl düğmesi gider."
            yt.ownerId == PartyState.myId -> "${yt.title ?: "Video"} · kontrol sende"
            else -> "${yt.ownerName} açtı: ${yt.title ?: "Video"}"
        }
        ytJoinBtn.visibility = if (yt == null) View.GONE else View.VISIBLE
        ytJoinBtn.text = if (yt?.ownerId == PartyState.myId) "▶ İzleme sayfasını aç (Chrome)" else "▶ Katıl · Chrome'da izle"
        bubbleBtn.text = when {
            !overlay -> "Sohbet baloncuğu: izin gerekli"
            PartyService.bubbleEnabled(this) -> "Sohbet baloncuğu: açık"
            else -> "Sohbet baloncuğu: kapalı"
        }

        if (renderedChat != PartyState.chat.size || PartyState.chat.isEmpty()) {
            renderedChat = PartyState.chat.size
            chatLog.text = PartyState.renderChat()
            chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun buildUi(): View {
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(28), px(if (wide) 10 else 20), px(28))
        }

        left.addView(TextView(this).apply {
            text = "Party"
            textSize = 34f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })
        left.addView(TextView(this).apply {
            text = "Netflix, YouTube, TV+… birlikte, aynı anda izleyin"
            textSize = 15f
            setTextColor(MUTED)
            setPadding(0, px(2), 0, px(18))
        })

        // Kurulum
        setupCard = card(left, "Kurulum")
        accessRow = row(setupCard, "")
        accessBtn = button(setupCard, "İzni ver", primary = false) { openAccessSettings() }
        hint(setupCard, "Ayarlarda Party'yi aç. \"Kısıtlı ayar\" uyarısı çıkarsa: Ayarlar → Uygulamalar → Party → " +
            "sağ üstte ⋮ → Kısıtlı ayarlara izin ver, sonra tekrar dene. Party yalnızca video uygulamasının " +
            "oynatma durumunu okur; bildirimlerini kaydetmez, bir yere göndermez.")
        notifRow = row(setupCard, "")
        notifBtn = button(setupCard, "Bildirime izin ver", primary = false) {
            if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        overlayRow = row(setupCard, "")
        overlayBtn = button(setupCard, "Baloncuğa izin ver", primary = false) { openOverlaySettings() }
        appsRow = row(setupCard, "")

        // Lobi
        lobbyCard = card(left, "Oda")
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
        lastRoomBtn = button(lobbyCard, "", primary = false) {
            prefs.getString("lastRoom", null)?.let { joinRoom(it) }
        }

        // Oda
        roomCard = card(left, "Oda kodu")
        roomCode = TextView(this).apply {
            textSize = 38f; typeface = Typeface.MONOSPACE; setTextColor(Color.WHITE)
            letterSpacing = 0.15f; setTextIsSelectable(true)
        }
        roomCard.addView(roomCode)
        connText = row(roomCard, "")
        peopleText = labeled(roomCard, "Kişiler")
        playerText = labeled(roomCard, "Oynatıcı")
        episodeText = row(roomCard, "").apply { setTextColor(MUTED); textSize = 13f }
        syncText = labeled(roomCard, "Son olay")
        shareBtn = button(roomCard, "", primary = true) {
            PartyState.shared?.let { s -> try { startActivity(Platforms.openIntent(this, s.url)) } catch (_: Throwable) {} }
        }
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        roomCard.addView(actions, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = px(10) })
        button(actions, "İzlemeye git", primary = true, weight = 1f) { openPlayer() }
        button(actions, "Davet et", primary = false, weight = 1f) { invite() }
        ytText = labeled(roomCard, "YouTube")
        ytJoinBtn = button(roomCard, "", primary = true) { joinYoutube() }
        val ytRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        roomCard.addView(ytRow, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = px(4) })
        ytInput = input(ytRow, "YouTube linkini yapıştır", "", weight = 1f).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_GO) { openYoutube(); true } else false }
        }
        button(ytRow, "Aç", primary = true) { openYoutube() }
        bubbleBtn = button(roomCard, "", primary = false) { toggleBubble() }
        button(roomCard, "Odadan ayrıl", primary = false) { PartyService.leave(this) }
        hint(roomCard, "Aynı uygulamada (Netflix, YouTube, TV+ …) aynı bölümü/videoyu açın. Biriniz oynatınca, " +
            "duraklatınca ya da sarınca diğerinde de olur. Sohbet ekranın kenarındaki baloncukta. Karşıya bir şey " +
            "açtırmak için uygulamada Paylaş → Party. YouTube için linki yapıştır ya da YouTube'da Paylaş → Party: " +
            "video herkeste Chrome'da açılır, kendi YouTube hesabınla izlersin (Premium'un varsa reklamsız).")

        // Sesli konuşma
        voiceCard = card(left, "Sesli konuşma")
        voiceText = row(voiceCard, "")
        micBtn = button(voiceCard, "", primary = true) {
            // hep açık modunda dokunuş aç/kapat; bas-konuş'ta dokunuşu aşağıdaki dokunma dinleyicisi işler
            if (PartyService.voiceMode(this) != "open") return@button
            if (!micReady()) return@button
            PartyService.current?.setMic(!PartyState.micOn)
        }
        micBtn.setOnTouchListener { v, e ->
            if (PartyService.voiceMode(this) != "ptt") return@setOnTouchListener false
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { if (micReady()) PartyService.current?.setMic(true); v.isPressed = true }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    PartyService.current?.setMic(false); v.isPressed = false
                }
            }
            true
        }
        modeBtn = button(voiceCard, "", primary = false) { toggleVoiceMode() }
        hint(voiceCard, "Kulaklık takın: hoparlörden izlerken dizinin sesi de mikrofona girer, karşı taraf yankı duyar. " +
            "Konuşma sesi medya sesiyle aynı düğmeden ayarlanır. Baloncukta: bas-konuş modunda baloncuğa basılı tut, " +
            "hep açık modunda paneldeki 🎤 ile aç/kapat.")

        // Sohbet
        val right = if (wide) LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(10), px(28), px(20), px(28))
        } else left
        chatCard = card(right, "Sohbet", fill = wide)
        chatLog = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f; setLineSpacing(0f, 1.2f) }
        chatScroll = ScrollView(this).apply { addView(chatLog) }
        chatCard.addView(chatScroll, if (wide) LinearLayout.LayoutParams(MATCH, 0, 1f) else LinearLayout.LayoutParams(MATCH, px(180)))
        val chatRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        chatCard.addView(chatRow, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = px(8) })
        chatInput = input(chatRow, "Mesaj yaz", "", weight = 1f).apply {
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEND) { sendChat(); true } else false }
        }
        button(chatRow, "Gönder", primary = true) { sendChat() }

        left.addView(TextView(this).apply {
            text = "Tanı: uygulamaların verdiği bilgiler"
            textSize = 13f; setTextColor(MUTED); gravity = Gravity.CENTER
            setPadding(0, px(6), 0, px(6))
            paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
            setOnClickListener { showDump() }
        })

        val leftScroll = ScrollView(this).apply { isFillViewport = true; addView(left) }
        if (!wide) return leftScroll.apply { setBackgroundColor(BG) }

        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(BG)
            addView(leftScroll, LinearLayout.LayoutParams(0, MATCH, 1f))
            addView(right, LinearLayout.LayoutParams(0, MATCH, 1f))
        }
    }

    // --- Görünüm yardımcıları -----------------------------------------------------------

    private fun card(parent: LinearLayout, title: String, fill: Boolean = false): LinearLayout {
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
        val lp = if (fill) LinearLayout.LayoutParams(MATCH, 0, 1f) else LinearLayout.LayoutParams(MATCH, WRAP)
        parent.addView(c, lp.apply { bottomMargin = px(14) })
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
        private const val REQ_MIC = 7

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
