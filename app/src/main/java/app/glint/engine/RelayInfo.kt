package app.glint.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * yt-dlp's details for a video (its -J output), changed so that ffmpeg reads the video's files
 * through a [ClipRelay]. yt-dlp then downloads the clip from these details (--load-info-json)
 * as it would from the link, and if that fails it reads the link again and downloads the usual
 * way.
 */
internal object RelayInfo {
    /** Headers that the relay sets itself, or that belong to one connection only. */
    private val OwnHeaders = setOf("range", "cookie", "host", "accept-encoding", "connection", "content-length")

    /** The parts of yt-dlp's cookie field that describe a cookie rather than being one. */
    private val CookieAttributes =
        setOf("domain", "path", "secure", "expires", "version", "httponly", "max-age", "samesite", "comment")

    /**
     * Points every file of [json] that is fetched with plain HTTPS at the relay, through
     * [register]. Null when [json] is not one video's details, or none of its files can go
     * through the relay (streams in pieces, such as HLS, are fetched by ffmpeg piece by piece
     * already).
     */
    fun rewrite(json: String, register: (ClipRelay.Source) -> String): String? {
        val start = json.indexOf('{')
        val end = json.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val root = runCatching { JSONObject(json.substring(start, end + 1)) }.getOrNull() ?: return null
        if (root.optString("_type", "video") != "video" || root.has("entries")) return null

        // One address can appear several times, such as a format and the format chosen from it.
        val relayed = HashMap<String, String>()
        var count = 0
        fun relay(format: JSONObject) {
            val url = format.optString("url")
            val protocol = format.optString("protocol")
            if (!url.startsWith("https://")) return
            if (protocol.isNotEmpty() && protocol != "https" && protocol != "http") return
            if (format.has("fragments") || format.has("fragment_base_url")) return
            format.put("url", relayed.getOrPut(url) { register(ClipRelay.Source(url, headers(format, root))) })
            count++
        }
        root.optJSONArray("formats").objects().forEach(::relay)
        root.optJSONArray("requested_formats").objects().forEach(::relay)
        if (root.has("url")) relay(root)
        return if (count > 0) root.toString() else null
    }

    /** The headers yt-dlp would send for [format], with its cookies as a Cookie header. */
    fun headers(format: JSONObject, root: JSONObject): Map<String, String> = buildMap {
        val given = format.optJSONObject("http_headers") ?: root.optJSONObject("http_headers")
        given?.keys()?.forEach { name ->
            val value = given.opt(name)
            if (value is String && name.lowercase() !in OwnHeaders) put(name, value)
        }
        val cookies = format.optString("cookies").ifEmpty { root.optString("cookies") }
        cookieHeader(cookies)?.let { put("Cookie", it) }
    }

    /**
     * A Cookie header from yt-dlp's cookie field, which writes each cookie with its attributes:
     * "a=1; Domain=.example.com; Path=/; Secure; b=2; Domain=…".
     */
    fun cookieHeader(field: String): String? =
        field.split(';')
            .map { it.trim() }
            .filter { part ->
                val name = part.substringBefore('=').trim()
                part.contains('=') && name.isNotEmpty() && name.lowercase() !in CookieAttributes
            }
            .joinToString("; ")
            .ifEmpty { null }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
}
