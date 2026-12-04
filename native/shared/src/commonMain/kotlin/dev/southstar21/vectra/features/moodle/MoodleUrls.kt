package dev.southstar21.vectra.features.moodle

/**
 * `moodle.example.edu/` → `https://moodle.example.edu`; null when it cannot be an address. The
 * scheme is read in any case, and `http://` becomes `https://` (apps may not use plain http, and
 * Moodle sites answer on https), except for a local test server.
 */
internal fun normalizeSiteUrl(address: String): String? {
    var text = address.trim().trimEnd('/')
    if (text.isEmpty() || text.any { it.isWhitespace() }) return null
    val rest = text.substringAfter("://")
    val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
    // A user name in the address (`localhost@evil.com`) only hides where it really goes.
    if ('@' in authority || '\\' in authority) return null
    val host = hostOf(authority)
    text = when (text.substringBefore("://", "").lowercase()) {
        "" -> "https://$text"
        "https" -> "https://$rest"
        "http" -> if (isLocalHost(host)) "http://$rest" else "https://$rest"
        else -> return null
    }
    // A link to a page inside the site still means the site (the slash lets a bare `/my` match too).
    text = "$text/"
    for (marker in listOf("/login/", "/my/", "/course/", "/mod/", "/user/", "/admin/", "/index.php", "/?")) {
        val at = text.indexOf(marker, startIndex = text.indexOf("://") + 3)
        if (at > 0) text = text.substring(0, at)
    }
    if (!host.contains('.') && !isLocalHost(host)) return null
    return text.trimEnd('/')
}

/** Scheme, host and port of a web address, compared as the browser would: null when it is not http(s). */
internal data class Origin(val scheme: String, val host: String, val port: Int?)

internal fun siteOrigin(url: String): Origin? {
    val scheme = url.substringBefore("://", "").lowercase()
    if (scheme != "http" && scheme != "https") return null
    val authority = authorityOf(url).lowercase()
    if (authority.isEmpty() || '@' in authority || '\\' in authority) return null
    val host = hostOf(authority).trimEnd('.')
    val portText = authority.removePrefix(hostOf(authority)).removePrefix(":")
    val port = if (portText.isEmpty()) null else portText.toIntOrNull() ?: return null
    // `:443` on https (`:80` on http) is the same place as no port at all.
    return Origin(scheme, host, port?.takeUnless { it == if (scheme == "https") HttpsPort else HttpPort })
}

/** `user@host:port` of [url], as written. */
internal fun authorityOf(url: String): String = url.substringAfter("://").takeWhile { it != '/' && it != '?' && it != '#' }

/** The host part of `host:port` (an IPv6 host keeps its brackets). */
private fun hostOf(authority: String): String =
    if (authority.startsWith('[')) authority.substringBefore(']') + "]" else authority.substringBefore(':')

/** A test server on this machine: the only place plain http is kept. Matched exactly, not by prefix. */
private fun isLocalHost(host: String): Boolean = host.lowercase().trimEnd('.') in LocalHosts

private val LocalHosts = setOf("localhost", "127.0.0.1", "[::1]")
private const val HttpsPort = 443
private const val HttpPort = 80
