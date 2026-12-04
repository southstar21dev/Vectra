package dev.southstar21.vectra.features.moodle

import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readAvailable
import kotlinx.io.Buffer
import kotlinx.io.buffered
import kotlinx.io.readByteArray
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import dev.southstar21.vectra.core.network.VectraJson
import dev.southstar21.vectra.core.util.runSuspendCatching
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.DelicateCryptographyApi
import dev.whyoleg.cryptography.algorithms.MD5
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.parameter
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.io.encoding.Base64

/** How a site wants its users to sign in, from `tool_mobile_get_public_config`. */
internal enum class MoodleLoginType {
    /** Username and password through `login/token.php`. */
    Password,

    /** The university's own sign-in page, in a browser. */
    Browser,
}

/** What Vectra learns about a site before signing in. */
internal data class MoodleSite(
    val url: String,
    val name: String,
    val loginType: MoodleLoginType,
    val launchUrl: String,
    /** "Lost password?" and similar: where Moodle sends people who cannot sign in. */
    val forgottenPasswordUrl: String?,
)

/** Moodle said no, with its own error code (`invalidtoken`, `invalidlogin`, ...). */
internal class MoodleException(val code: String, message: String, cause: Throwable? = null) : IllegalStateException(message, cause) {
    /** The key no longer works: the user must link again (MO_E01). */
    val keyExpired: Boolean get() = code in ExpiredCodes

    private companion object {
        val ExpiredCodes = setOf("invalidtoken", "accessexception", "servicerequireslogin", "usernotfullysetup")
    }
}

/** The address cannot be read as a Moodle site that lets apps in. */
internal class NotAMoodleSiteException(message: String) : IllegalStateException(message)

/**
 * Moodle's mobile web services, called from the device over its own connection: the same
 * service the official Moodle app uses (`moodle_mobile_app`). Nothing passes through Vectra's server.
 */
internal class MoodleApi(private val http: HttpClient) {

    /** Reads [address] as a Moodle site and how it signs people in. */
    suspend fun site(address: String): MoodleSite {
        val url = normalizeSiteUrl(address) ?: notMoodle("That doesn't look like a web address.")
        val body = """[{"index":0,"methodname":"tool_mobile_get_public_config","args":{}}]"""
        val res = runSuspendCatching {
            http.post("$url/lib/ajax/service-nologin.php?info=tool_mobile_get_public_config&lang=en") {
                noStore()
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }.getOrElse { notMoodle("Couldn't reach $url. Check the address and your connection.") }
        val first = runCatching { VectraJson.parseToJsonElement(res.bodyAsText()).jsonArray.first().jsonObject }.getOrNull()
            ?: notMoodle("That address isn't a Moodle site, or it doesn't let apps sign in.")
        if (first.bool("error") == true) notMoodle("This Moodle doesn't let apps sign in. Ask your university to turn on the Moodle app.")
        val data = first["data"] as? JsonObject ?: notMoodle("That address isn't a Moodle site.")
        val www = data.str("httpswwwroot") ?: data.str("wwwroot") ?: url
        return MoodleSite(
            url = www.trimEnd('/'),
            name = data.str("sitename")?.let(::stripTags)?.ifBlank { null } ?: www.substringAfter("://").substringBefore('/'),
            loginType = if (data.long("typeoflogin") == 1L) MoodleLoginType.Password else MoodleLoginType.Browser,
            launchUrl = data.str("launchurl") ?: "${www.trimEnd('/')}/admin/tool/mobile/launch.php",
            forgottenPasswordUrl = data.str("forgottenpasswordurl"),
        )
    }

    /** Username and password for a Moodle key. */
    suspend fun passwordLogin(site: MoodleSite, username: String, password: String): Pair<String, String?> {
        val res = http.submitForm(
            "${site.url}/login/token.php",
            Parameters.build {
                append("username", username)
                append("password", password)
                append("service", SERVICE)
            },
        ) { noStore() }
        val obj = parseObject(res)
        obj.str("token")?.let { return it to obj.str("privatetoken") }
        val code = obj.str("errorcode") ?: "invalidlogin"
        val message = when (code) {
            "invalidlogin" -> "That username or password isn't right."
            "enablewsdescription", "servicenotavailable" -> "This Moodle doesn't let apps sign in."
            else -> obj.str("error")?.let(::stripTags) ?: "Moodle didn't accept the sign-in."
        }
        throw MoodleException(code, message)
    }

    /** The page that runs the university's sign-in and ends at `moodlemobile://token=...`. */
    fun browserLoginUrl(site: MoodleSite, passport: String): String =
        "${site.launchUrl}?service=$SERVICE&passport=${passport.encodeURLParameter()}&urlscheme=$CALLBACK_SCHEME"

    /**
     * The key in the sign-in's callback [url]. Moodle signs it with md5(site + passport), so a
     * callback that does not carry the [passport] this sign-in started with is refused.
     */
    suspend fun keyFromCallback(site: MoodleSite, passport: String, url: String): Pair<String, String?> {
        val encoded = url.substringAfter("token=", "").trim().trimEnd('/')
        if (encoded.isEmpty()) badCallback("Moodle didn't send a key back. Try again.")
        val decoded = runCatching { Base64.Default.decode(encoded).decodeToString() }.getOrNull()
            ?: badCallback("Moodle sent back something unreadable. Try again.")
        val parts = decoded.split(":::")
        if (parts.size < 2) badCallback("Moodle sent back something unreadable. Try again.")
        val expected = setOf(md5Hex(site.url + passport), md5Hex(site.url.replaceFirst("https://", "http://") + passport))
        if (parts[0] !in expected) badCallback("That sign-in didn't come from this Moodle. Try again.")
        return parts[1] to parts.getOrNull(2)?.ifBlank { null }
    }

    /** One web service call. Throws [MoodleException] for Moodle's own errors. */
    suspend fun call(site: String, token: String, function: String, params: Map<String, String> = emptyMap()): JsonElement {
        val res = http.submitForm(
            "$site/webservice/rest/server.php",
            Parameters.build {
                append("wstoken", token)
                append("wsfunction", function)
                append("moodlewsrestformat", "json")
                params.forEach { (k, v) -> append(k, v) }
            },
        ) { noStore() }
        if (!res.status.isSuccess()) throw MoodleException("http${res.status.value}", "Moodle answered with an error (${res.status.value}).")
        val element = VectraJson.parseToJsonElement(res.bodyAsText())
        (element as? JsonObject)?.let { obj ->
            val code = obj.str("errorcode")
            if (obj.str("exception") != null || code != null) {
                throw MoodleException(code ?: "error", obj.str("message")?.let(::stripTags) ?: "Moodle returned an error.")
            }
        }
        return element
    }

    /**
     * A course file ([url] from the course contents of [site]), with the key the web service file
     * download needs. Read in chunks, so a file over [maxBytes] is refused without holding it all.
     */
    suspend fun download(site: String, url: String, token: String, maxBytes: Long): ByteArray =
        http.prepareGet(ownFileUrl(site, url)) {
            noStore()
            parameter("token", token)
        }.execute { res ->
            refusal(res, res.headers[HttpHeaders.ContentLength]?.toLongOrNull(), maxBytes, TooLargeToRead)?.let { throw it }
            val channel = res.bodyAsChannel()
            val out = Buffer()
            val buffer = ByteArray(DownloadChunk)
            while (true) {
                val n = channel.readAvailable(buffer, 0, buffer.size)
                if (n < 0) break
                if (out.size + n > maxBytes) throw MoodleException("toolarge", TooLargeToRead)
                out.write(buffer, 0, n)
            }
            val bytes = out.readByteArray()
            // A wrong or expired key answers with a JSON error instead of the file, not always labelled as JSON.
            val error = if (bytes.firstOrNull() == '{'.code.toByte()) {
                runCatching { VectraJson.parseToJsonElement(bytes.decodeToString()) as? JsonObject }.getOrNull()?.takeIf { it.str("errorcode") != null }
            } else null
            if (error != null) throw MoodleException(error.str("errorcode")!!, error.str("message") ?: "Moodle returned an error.")
            bytes
        }

    /**
     * Streams a course file of [site] into [target] with the key, reporting bytes so far and the
     * size (when Moodle sends it). Written beside it first and moved into place when complete, so
     * a broken download is never taken for the file. Refuses anything over [maxBytes].
     */
    suspend fun downloadTo(site: String, url: String, token: String, target: Path, maxBytes: Long, onProgress: (Long, Long?) -> Unit) {
        http.prepareGet(ownFileUrl(site, url)) {
            noStore()
            parameter("token", token)
        }.execute { res ->
            val length = res.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            refusal(res, length, maxBytes, TooLargeToOpen)?.let { throw it }
            val partial = Path(target.parent!!, target.name + ".part")
            val channel = res.bodyAsChannel()
            val buffer = ByteArray(DownloadChunk)
            var total = 0L
            try {
                SystemFileSystem.sink(partial).buffered().use { sink ->
                    while (true) {
                        val n = channel.readAvailable(buffer, 0, buffer.size)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) throw MoodleException("toolarge", TooLargeToOpen)
                        sink.write(buffer, 0, n)
                        onProgress(total, length)
                    }
                }
                SystemFileSystem.atomicMove(partial, target)
            } finally {
                if (SystemFileSystem.exists(partial)) SystemFileSystem.delete(partial, mustExist = false)
            }
        }
    }

    /** Why a file download can't go ahead: an HTTP error, too large, or a JSON error for a refused key. */
    private suspend fun refusal(res: HttpResponse, length: Long?, maxBytes: Long, tooLarge: String): MoodleException? {
        if (!res.status.isSuccess()) return MoodleException("http${res.status.value}", "Moodle didn't hand over the file (${res.status.value}).")
        if (length != null && length > maxBytes) return MoodleException("toolarge", tooLarge)
        if (res.contentType()?.match(ContentType.Application.Json) != true) return null
        // A wrong or expired key answers with a JSON error instead of the file.
        val error = runCatching { VectraJson.parseToJsonElement(res.bodyAsText()) as? JsonObject }.getOrNull()
        return MoodleException(error?.str("errorcode") ?: "badresponse", error?.str("message") ?: "Moodle returned an error.")
    }

    private suspend fun parseObject(res: HttpResponse): JsonObject =
        runCatching { VectraJson.parseToJsonElement(res.bodyAsText()).jsonObject }.getOrNull()
            ?: throw MoodleException("badresponse", "Moodle answered with something unreadable.")

    private fun io.ktor.client.request.HttpRequestBuilder.noStore() {
        // The key and the user's data must never land in the HTTP cache.
        header(HttpHeaders.CacheControl, "no-cache, no-store")
    }

    companion object {
        const val SERVICE = "moodle_mobile_app"
        const val CALLBACK_SCHEME = "moodlemobile"

        /**
         * [url] when it may carry the key: on the linked [site]'s own host, over https (plain http only
         * for a local test server). A file entry pointing anywhere else never gets the key.
         */
        internal fun ownFileUrl(site: String, url: String): String {
            fun origin(u: String): Pair<String, String> =
                u.substringBefore("://", "").lowercase() to u.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#').lowercase()
            val (scheme, host) = origin(url)
            val secure = scheme == "https" || (scheme == "http" && host.startsWith("localhost"))
            if (!secure || host.isEmpty() || origin(site) != scheme to host) throw MoodleException("foreignfile", "That file isn't on your Moodle site.")
            return url
        }
    }
}

private fun notMoodle(message: String): Nothing = throw NotAMoodleSiteException(message)

private fun badCallback(message: String): Nothing = throw MoodleException("nologin", message)

/** Moodle signs the sign-in callback with MD5; it only ties the callback to this sign-in, it protects nothing stored. */
@OptIn(DelicateCryptographyApi::class)
private suspend fun md5Hex(text: String): String =
    CryptographyProvider.Default.get(MD5).hasher().hash(text.encodeToByteArray())
        .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

/**
 * `moodle.example.edu/` → `https://moodle.example.edu`; null when it cannot be an address. The
 * scheme is read in any case, and `http://` becomes `https://` (apps may not use plain http, and
 * Moodle sites answer on https), except for a local test server.
 */
internal fun normalizeSiteUrl(address: String): String? {
    var text = address.trim().trimEnd('/')
    if (text.isEmpty() || text.any { it.isWhitespace() }) return null
    val rest = text.substringAfter("://")
    text = when (text.substringBefore("://", "").lowercase()) {
        "" -> "https://$text"
        "https" -> "https://$rest"
        "http" -> if (rest.startsWith("localhost")) "http://$rest" else "https://$rest"
        else -> return null
    }
    // A link to a page inside the site still means the site (the slash lets a bare `/my` match too).
    text = "$text/"
    for (marker in listOf("/login/", "/my/", "/course/", "/mod/", "/user/", "/admin/", "/index.php", "/?")) {
        val at = text.indexOf(marker, startIndex = text.indexOf("://") + 3)
        if (at > 0) text = text.substring(0, at)
    }
    val host = text.substringAfter("://").substringBefore('/')
    if (!host.contains('.') && !host.startsWith("localhost")) return null
    return text.trimEnd('/')
}

/** Moodle's HTML (announcements, site names) as plain text. */
internal fun stripTags(html: String): String = html
    .replace(Regex("(?i)<br\\s*/?>|</p>|</div>|</li>"), "\n")
    .replace(Regex("<[^>]+>"), "")
    .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
    .replace("&quot;", "\"").replace("&#39;", "'").replace("&#039;", "'")
    .replace(Regex("[ \\t]+"), " ")
    .replace(Regex("\\n\\s*\\n+"), "\n\n")
    .trim()

private const val TooLargeToRead = "The file is too large to read."
private const val TooLargeToOpen = "The file is too large to open here."

/** How much of a downloaded file is read at a time. */
private const val DownloadChunk = 64 * 1024

/** Text kept from a course page's HTML, at most this long. */
internal const val PageTextChars = 60_000

/**
 * The text of a course page's HTML, keeping a table's cells apart (" | ") and its rows, list
 * items and headings on their own lines, so a grading table or list still reads as one.
 */
internal fun pageText(html: String): String = stripTags(
    html.replace(Regex("(?i)</t[dh]>"), " | ").replace(Regex("(?i)</tr>|</h[1-6]>|<(?:ul|ol|li|p|div|h[1-6]|table|tr)\\b[^>]*>"), "\n"),
).replace(Regex("&#(x[0-9a-fA-F]+|[0-9]+);")) { m ->
    val v = m.groupValues[1]
    val code = if (v.startsWith("x")) v.drop(1).toIntOrNull(16) else v.toIntOrNull()
    code?.takeIf { it in 32..0xFFFF }?.toChar()?.toString() ?: " "
}.lines().joinToString("\n") { it.trim().removeSuffix("|").trim() }.replace(Regex("\n{2,}"), "\n").trim().take(PageTextChars)

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
internal fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.toLong()
internal fun JsonObject.dbl(key: String): Double? = (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
internal fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.contentOrNull?.let {
    when (it) {
        "true", "1" -> true
        "false", "0" -> false
        else -> null
    }
}
internal fun JsonObject.arr(key: String): List<JsonObject> = (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
