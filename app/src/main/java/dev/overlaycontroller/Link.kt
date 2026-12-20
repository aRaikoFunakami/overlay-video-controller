package dev.overlaycontroller

import java.net.URI

// Receivers open only https links to these hosts. Anyone on the LAN can connect, so this list is the trust boundary.
private val ALLOWED_HOSTS = setOf("tver.jp", "youtube.com", "www.youtube.com", "m.youtube.com", "youtu.be")
private val TRACKING_PARAMS = Regex("^(si|pp|feature|utm_.*)$")

// Prime Video (devlog 36): only a title, by its id. Its other deep links open settings or a payment return page.
// The app's verified link hosts (devlog 35). /detail becomes /watch: that plays the title when the account may
// watch it, and falls back to the title page when not (UnentitledFallbackToDetailPage).
private val PRIME_HOSTS = setOf("app.primevideo.com", "watch.amazon.com", "watch.amazon.co.jp", "watch.amazon.co.uk", "watch.amazon.de")
private val PRIME_TITLE = Regex("^amzn1\\.dv\\.gti\\.[0-9a-fA-F-]{36}$")

// Disney+ (devlog 41): a title page, by its entity id, as the share sheet gives it. The link opens the title page
// only; no link we know of starts playback.
private val DISNEY_TITLE = Regex("^/browse/entity-[0-9a-fA-F-]{36}$")

/** First https link to an allowed host in [text], without tracking parameters; null if there is none. */
fun cleanLink(text: String): String? {
    val raw = Regex("""https://\S+""").find(text)?.value ?: return null
    val uri = runCatching { URI(raw) }.getOrNull() ?: return null
    val host = uri.host?.lowercase() ?: return null
    if (uri.rawUserInfo != null || uri.port != -1) return null
    if (host in PRIME_HOSTS) {
        if (uri.rawPath !in setOf("/detail", "/watch")) return null
        val gti = uri.rawQuery?.split('&')?.firstOrNull { it.startsWith("gti=") }?.substringAfter('=')?.takeIf { PRIME_TITLE.matches(it) }
        return gti?.let { "https://$host/watch?gti=$it" }
    }
    if (host == "www.disneyplus.com") return uri.rawPath?.takeIf { DISNEY_TITLE.matches(it) }?.let { "https://$host$it" }
    if (host !in ALLOWED_HOSTS) return null
    val query = uri.rawQuery?.split('&')
        ?.filterNot { TRACKING_PARAMS.matches(it.substringBefore('=')) }
        ?.joinToString("&")?.ifEmpty { null }
    return "https://$host${uri.rawPath.orEmpty()}" + (query?.let { "?$it" } ?: "")
}
