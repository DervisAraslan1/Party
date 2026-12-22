package com.omega.party

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * YouTube ortak izleme: video Party'nin web sayfasında (party.voidsoft.com.tr/w/KOD) Chrome'da oynar.
 * Uygulama içi WebView'de YouTube'a giriş yapılamadığı için Premium yalnızca tarayıcıda geçerli.
 * Sayfa, uygulamanın kimliğiyle (#u=) bağlanır: sunucu ikisini aynı kişi sayar.
 */
object YouTube {
    private val ID_RE = Regex("^[A-Za-z0-9_-]{11}$")
    private val URL_RE = Regex("""https?://\S+""")
    private const val CHROME = "com.android.chrome"

    /** Metindeki ilk YouTube video bağlantısından (ya da çıplak kimlikten) video kimliği. */
    fun videoId(text: String): String? {
        val s = text.trim()
        if (ID_RE.matches(s)) return s
        for (m in URL_RE.findAll(s)) {
            val raw = m.value.trimEnd('.', ',', ')', '"', '”', '\'')
            val uri = try { Uri.parse(raw) } catch (_: Throwable) { continue }
            val host = uri.host?.lowercase()?.removePrefix("www.")?.removePrefix("m.")?.removePrefix("music.") ?: continue
            val seg = uri.pathSegments
            val id = when (host) {
                "youtu.be" -> seg.firstOrNull()
                "youtube.com", "youtube-nocookie.com" -> uri.getQueryParameter("v")
                    ?: seg.takeIf { it.size >= 2 && it[0] in setOf("shorts", "live", "embed", "v") }?.get(1)
                else -> null
            }
            if (id != null && ID_RE.matches(id)) return id
        }
        return null
    }

    fun watchUrl(room: String): String =
        "https://party.voidsoft.com.tr/w/$room#u=${Uri.encode(PartyState.myId)}&n=${Uri.encode(PartyState.myName)}"

    /** Chrome kuruluysa onda, değilse varsayılan tarayıcıda açan intent. */
    fun playerIntent(ctx: Context, room: String): Intent {
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl(room))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val chrome = Intent(i).setPackage(CHROME)
        return if (chrome.resolveActivity(ctx.packageManager) != null) chrome else i
    }

    fun openPlayer(ctx: Context, room: String): Boolean = try {
        ctx.startActivity(playerIntent(ctx, room)); true
    } catch (_: ActivityNotFoundException) { false }
}
