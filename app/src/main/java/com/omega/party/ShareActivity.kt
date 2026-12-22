package com.omega.party

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast

/**
 * Yayın uygulamasında (Netflix, YouTube, TV+ …) "Paylaş → Party": bağlantıyı odaya gönderir ve hemen kapanır.
 * Netflix'in paylaşım metni genelde: "…"Dizi Adı"… https://www.netflix.com/title/123?s=a&…"
 */
class ShareActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
        finish()
    }

    private fun handle(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        val text = i.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
        val subject = i.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
        val url = URL_RE.find(text)?.value?.trimEnd('.', ',', ')', '"', '”')
        if (url == null || !Platforms.isAllowedUrl(url)) {
            toast("Desteklenen bir video bağlantısı bulunamadı"); return
        }
        val svc = PartyService.current
        if (PartyState.room == null || svc == null) { toast("Önce Party'de bir odaya gir"); return }
        if (PartyState.others.isEmpty()) { toast("Odada henüz kimse yok"); return }
        val title = titleFrom(text, subject, url)
        if (svc.sendShare(title, url)) toast("Odaya gönderildi: $title") else toast("Gönderilemedi, bağlantı yok")
    }

    /** Tırnak içindeki ad → konu satırı → bağlantıdan önceki metin. */
    private fun titleFrom(text: String, subject: String, url: String): String {
        QUOTED_RE.find(text)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        subject.trim().takeIf { it.isNotEmpty() && !it.contains("http") }?.let { return it.take(80) }
        val before = text.substringBefore("http").trim().trimEnd(':', '-', '–').trim()
        return before.take(80).ifEmpty { Platforms.byUrl(url)?.name ?: "Video" }
    }

    private fun toast(s: String) = Toast.makeText(applicationContext, s, Toast.LENGTH_SHORT).show()

    companion object {
        private val URL_RE = Regex("""https?://[^\s]+""")
        private val QUOTED_RE = Regex("""["“«„]([^"”»“]{1,80})["”»“]""")
    }
}
