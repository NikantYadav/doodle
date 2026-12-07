package dev.frizz.tablet.tools

import java.net.URI

/** URL rules for the in-app web view and article links: https only, a real host, no credentials, no control characters. */
object UrlPolicy {
    private const val MAX_LEN = 2048

    /** Returns the cleaned URL if it is acceptable, otherwise null. */
    fun normalize(raw: String?): String? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty() || s.length > MAX_LEN) return null
        if (s.any { it.isWhitespace() || it.isISOControl() }) return null
        val u = try { URI(s) } catch (_: Exception) { return null }
        if (!"https".equals(u.scheme, ignoreCase = true)) return null
        if (u.rawUserInfo != null) return null
        val host = u.host?.takeIf { it.isNotBlank() } ?: return null
        if (host.startsWith(".") || host.endsWith("..")) return null
        return s
    }

    fun isAllowed(raw: String?): Boolean = normalize(raw) != null

    /** Host for display ("www." stripped). */
    fun host(raw: String?): String =
        try { URI(raw ?: "").host.orEmpty().removePrefix("www.") } catch (_: Exception) { "" }

    private val YT_HOSTS = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "youtu.be", "music.youtube.com")

    fun isYouTube(raw: String?): Boolean = host(raw).let { it in YT_HOSTS || it == "youtube.com" }
}
