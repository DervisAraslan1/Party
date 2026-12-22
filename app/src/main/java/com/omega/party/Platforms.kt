package com.omega.party

import android.content.Context
import android.content.Intent
import android.net.Uri

/** Bilinen bir yayın uygulaması: paket(ler)i ve paylaşım bağlantılarının alan adları. */
/** [noSync]: uygulama medya oturumu vermiyor (TV+) → yalnız bağlantı paylaşımı, oynat/duraklat/sar senkronu yok. */
data class Platform(val name: String, val pkgs: List<String>, val hosts: List<String>, val noSync: Boolean = false)

/**
 * Party herhangi bir uygulamanın medya oturumunu izleyebilir; bu liste yalnızca
 * (1) birden fazla oturum varken video uygulamasını öne almak, (2) güzel ad göstermek,
 * (3) paylaşılan bağlantıların hangi sitelerden kabul edileceği için.
 */
object Platforms {
    val NETFLIX = Platform("Netflix", listOf("com.netflix.mediaclient"), listOf("netflix.com"))

    val known = listOf(
        NETFLIX,
        Platform("YouTube", listOf("com.google.android.youtube", "com.google.android.apps.youtube.kids",
            "app.revanced.android.youtube"), listOf("youtube.com", "youtu.be")),
        // TV+ oynatırken medya oturumu da medya bildirimi de vermiyor (kullanıcı cihazında tanıyla görüldü, 2026-12)
        Platform("TV+", listOf("com.turkcell.ott"), listOf("tvplus.com.tr"), noSync = true),
        Platform("BluTV", listOf("com.dsmart.blu.android"), listOf("blutv.com")),
        Platform("Disney+", listOf("com.disney.disneyplus"), listOf("disneyplus.com")),
        Platform("Prime Video", listOf("com.amazon.avod.thirdpartyclient"), listOf("primevideo.com")),
        Platform("HBO Max", listOf("com.wbd.stream", "com.hbo.hbonow"), listOf("max.com", "hbomax.com")),
        Platform("Exxen", emptyList(), listOf("exxen.com")),
        Platform("Gain", emptyList(), listOf("gain.tv")),
        Platform("puhutv", emptyList(), listOf("puhutv.com")),
        Platform("tabii", emptyList(), listOf("tabii.com")),
        Platform("TOD", emptyList(), listOf("tod.tv")),
        Platform("Twitch", listOf("tv.twitch.android.app"), listOf("twitch.tv")),
    )

    /** Müzik/podcast uygulamaları: arkada çalsalar da izlenecek oturum sayılmaz. */
    private val audio = setOf(
        "com.spotify.music", "com.google.android.apps.youtube.music", "deezer.android.app",
        "com.apple.android.music", "com.soundcloud.android", "com.amazon.mp3", "com.aspiro.tidal",
        "com.sec.android.app.music", "com.miui.player", "com.google.android.apps.podcasts",
        "fm.castbox.audiobook.radio.podcast", "au.com.shiftyjelly.pocketcasts", "com.shazam.android",
        "fm.player", "com.audible.application",
    )

    fun byPackage(pkg: String?): Platform? = pkg?.let { p -> known.firstOrNull { p in it.pkgs } }

    fun isAudio(pkg: String) = pkg in audio

    /** Uygulamanın görünen adı: bilinen platform adı → telefondaki uygulama adı → paket adı. */
    fun appName(ctx: Context, pkg: String?): String {
        if (pkg.isNullOrEmpty()) return "uygulama"
        byPackage(pkg)?.let { return it.name }
        return try {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Throwable) { pkg }
    }

    fun byUrl(url: String): Platform? {
        val u = try { Uri.parse(url) } catch (_: Throwable) { return null }
        if (u.scheme != "https") return null
        val host = u.host?.lowercase() ?: return null
        return known.firstOrNull { p -> p.hosts.any { host == it || host.endsWith(".$it") } }
    }

    /** Karşıdan gelen/paylaşılan bağlantı yalnızca bilinen yayın sitelerindense kabul edilir. */
    fun isAllowedUrl(url: String) = byUrl(url) != null

    /** Bağlantıyı ilgili uygulamada açan intent (kurulu değilse tarayıcı / sistemin seçtiği uygulama). */
    fun openIntent(ctx: Context, url: String): Intent {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        byUrl(url)?.pkgs?.forEach { pkg ->
            val i = Intent(view).setPackage(pkg)
            if (i.resolveActivity(ctx.packageManager) != null) return i
        }
        return view
    }
}
