package dev.brahmkshatriya.echo.extension.nalivypodcast

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** A podcast show: title, author, artwork and the publisher's RSS/Atom feed URL. */
data class Show(
    val feedUrl: String,
    val title: String,
    val author: String,
    val artwork: String,
    val description: String
)

/** One episode: its audio enclosure URL is the direct stream. */
data class Episode(
    val id: String,
    val title: String,
    val enclosure: String,
    val mime: String,
    val durationMs: Long,
    val published: String,
    val description: String,
    val artwork: String
)

/**
 * Podcast RSS + Atom reader and iTunes Search directory. No login, no API key:
 * iTunes is used only to find the publisher feed URL; audio always comes from the feed enclosure.
 */
object RssFeed {
    private const val UA = "NalivyPodcast/1.0"
    private const val MAX_BYTES = 8 * 1024 * 1024
    private const val ITUNES_SEARCH = "https://itunes.apple.com/search"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private class Cached(val at: Long, val show: Show, val episodes: List<Episode>)
    private val cache = LinkedHashMap<String, Cached>()

    fun sha1(text: String): String {
        val bytes = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun showId(feedUrl: String): String = "show:" + sha1(feedUrl)

    fun showFromPlaylistId(playlistId: String, extras: Map<String, String>): Show? {
        val feed = extras["feed"]?.takeIf { it.startsWith("http") } ?: return null
        val title = extras["showTitle"].orEmpty().ifBlank { "Podcast" }
        return Show(feed, title, extras["showAuthor"].orEmpty(), extras["showArt"].orEmpty(), extras["showDesc"].orEmpty())
    }

    fun httpGet(url: String, accept: String = "*/*", timeoutMs: Int = 20000): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", accept)
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) error("HTTP $code for $url")
            connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_BYTES) break
                    out.write(buffer, 0, read)
                }
                var text = out.toString("UTF-8")
                if (text.startsWith("\uFEFF")) text = text.substring(1)
                return text
            }
        } finally {
            connection.disconnect()
        }
    }

    // ── iTunes directory (shows only) ───────────────────────────────────────────

    fun searchDirectory(term: String, limit: Int = 25): List<Show> {
        val query = URLEncoder.encode(term, "UTF-8")
        val url = "$ITUNES_SEARCH?media=podcast&entity=podcast&limit=$limit&term=$query"
        val body = httpGet(url, "application/json", 12000)
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyList()
        val results = root["results"] as? JsonArray ?: return emptyList()
        val out = ArrayList<Show>()
        for (item in results) {
            val obj = item as? JsonObject ?: continue
            val feed = obj["feedUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (!feed.startsWith("http://") && !feed.startsWith("https://")) continue
            val title = obj["collectionName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (title.isEmpty()) continue
            val author = obj["artistName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val artwork = obj["artworkUrl600"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: hdArt(obj["artworkUrl100"]?.jsonPrimitive?.contentOrNull.orEmpty())
            out.add(Show(feed, title, author.ifBlank { "Podcast" }, artwork, ""))
        }
        return out.distinctBy { it.feedUrl }
    }

    // ── Top charts (home feed when nothing is followed yet) ─────────────────────

    private class Charts(val at: Long, val shows: List<Show>)
    private val chartsCache = HashMap<String, Charts>()

    /** Apple Podcasts top shows for a country. The chart gives ids; one lookup call adds the feeds. */
    fun topShows(country: String, limit: Int = 20): List<Show> {
        val key = country.lowercase(Locale.ROOT)
        val now = System.currentTimeMillis()
        synchronized(chartsCache) {
            chartsCache[key]?.let { if (now - it.at < 30 * 60_000L) return it.shows.take(limit) }
        }
        val chartUrl = "https://rss.marketingtools.apple.com/api/v2/$key/podcasts/top/25/podcasts.json"
        val root = json.parseToJsonElement(httpGet(chartUrl, "application/json", 12000)) as? JsonObject
            ?: return emptyList()
        val results = ((root["feed"] as? JsonObject)?.get("results") as? JsonArray) ?: return emptyList()
        val order = ArrayList<String>()
        val names = HashMap<String, String>()
        val authors = HashMap<String, String>()
        val arts = HashMap<String, String>()
        for (item in results) {
            val obj = item as? JsonObject ?: continue
            val id = obj["id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (id.isEmpty()) continue
            order.add(id)
            names[id] = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            authors[id] = obj["artistName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            arts[id] = hdArt(obj["artworkUrl100"]?.jsonPrimitive?.contentOrNull.orEmpty())
            if (order.size >= 25) break
        }
        if (order.isEmpty()) return emptyList()
        val lookupUrl = "https://itunes.apple.com/lookup?id=" + order.joinToString(",") + "&entity=podcast"
        val lookupRoot = runCatching {
            json.parseToJsonElement(httpGet(lookupUrl, "application/json", 12000)) as? JsonObject
        }.getOrNull() ?: return emptyList()
        val lookupResults = lookupRoot["results"] as? JsonArray ?: return emptyList()
        val byId = HashMap<String, Show>()
        for (entry in lookupResults) {
            val obj = entry as? JsonObject ?: continue
            val id = obj["collectionId"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val feed = obj["feedUrl"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (!feed.startsWith("http://") && !feed.startsWith("https://")) continue
            val title = names[id]?.takeIf { it.isNotBlank() }
                ?: obj["collectionName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (title.isEmpty()) continue
            val author = authors[id]?.takeIf { it.isNotBlank() }
                ?: obj["artistName"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val art = obj["artworkUrl600"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: arts[id]?.takeIf { it.isNotBlank() }.orEmpty()
            byId[id] = Show(feed, title, author.ifBlank { "Podcast" }, art, "")
        }
        val shows = order.mapNotNull { byId[it] }.distinctBy { it.feedUrl }
        synchronized(chartsCache) { chartsCache[key] = Charts(now, shows) }
        return shows.take(limit)
    }

    /** Apple artwork URLs end with a size like 100x100bb.jpg: ask for 600x600 instead of 100. */
    private fun hdArt(url: String): String {
        if (!url.startsWith("http")) return url
        return url.replace(Regex("""/\d+x\d+"""), "/600x600")
    }

    // ── Feed download + parse (cached 2 minutes) ────────────────────────────────

    fun load(feedUrl: String): Pair<Show, List<Episode>> {
        val now = System.currentTimeMillis()
        synchronized(cache) {
            cache[feedUrl]?.let { if (now - it.at < 120_000L) return it.show to it.episodes }
        }
        val xml = httpGet(feedUrl, "application/rss+xml, application/atom+xml, application/xml, text/xml, */*", 20000)
        val parsed = parse(xml, feedUrl)
        synchronized(cache) {
            if (cache.size >= 12) cache.remove(cache.keys.first())
            cache[feedUrl] = Cached(now, parsed.first, parsed.second)
        }
        return parsed
    }

    fun parse(xml: String, feedUrl: String): Pair<Show, List<Episode>> {
        val doc = try {
            val factory = DocumentBuilderFactory.newInstance()
            runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            factory.isExpandEntityReferences = false
            factory.newDocumentBuilder().parse(xml.byteInputStream(Charsets.UTF_8))
        } catch (e: Exception) {
            throw IllegalStateException("Podcast feed is not valid RSS/Atom: ${e.message ?: e.javaClass.simpleName}")
        }
        val root = doc.documentElement ?: error("Empty podcast feed")
        val isAtom = root.nodeName.equals("feed", true)
        if (isAtom) return parseAtom(root, feedUrl)

        val channel = elements(root, "channel").firstOrNull() ?: root
        val channelTitle = childText(channel, "title").ifBlank { hostOf(feedUrl) }
        val author = childText(channel, "itunes:author").ifBlank { childText(channel, "managingEditor") }.ifBlank { channelTitle }
        var artwork = attrOf(firstElement(channel, "itunes:image"), "href")
        if (artwork.isBlank()) artwork = childText(firstElement(channel, "image"), "url")
        val description = cleanText(childText(channel, "description").ifBlank { childText(channel, "itunes:summary") })

        val episodes = ArrayList<Episode>()
        for (item in elements(channel, "item")) {
            val title = childText(item, "title").ifBlank { "Episode" }
            val enclosure = firstElement(item, "enclosure")
            val url = attrOf(enclosure, "url").trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue
            val guid = childText(item, "guid").ifBlank { url }
            val mime = attrOf(enclosure, "type").trim()
            val duration = parseDuration(childText(item, "itunes:duration"))
            val pub = childText(item, "pubDate")
            var art = attrOf(firstElement(item, "itunes:image"), "href")
            if (art.isBlank()) art = artwork
            val desc = cleanText(childText(item, "description").ifBlank { childText(item, "itunes:summary") })
            episodes.add(Episode(episodeId(feedUrl, guid), title, url, mime, duration, pub, desc, art))
        }
        val show = Show(feedUrl, channelTitle, author, artwork, description)
        return show to episodes
    }

    private fun parseAtom(root: Element, feedUrl: String): Pair<Show, List<Episode>> {
        val title = childText(root, "title").ifBlank { hostOf(feedUrl) }
        val author = childText(firstElement(root, "author"), "name").ifBlank { title }
        var artwork = attrOf(firstElement(root, "itunes:image"), "href")
        if (artwork.isBlank()) artwork = attrOf(firstElement(root, "logo"), "href")
        val description = cleanText(childText(root, "subtitle"))
        val episodes = ArrayList<Episode>()
        for (entry in elements(root, "entry")) {
            val link = elements(entry, "link").firstOrNull {
                attrOf(it, "rel").equals("enclosure", true) || attrOf(it, "type").startsWith("audio/", true)
            } ?: continue
            val url = attrOf(link, "href").trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue
            val guid = childText(entry, "id").ifBlank { url }
            episodes.add(
                Episode(
                    id = episodeId(feedUrl, guid),
                    title = childText(entry, "title").ifBlank { "Episode" },
                    enclosure = url,
                    mime = attrOf(link, "type").trim(),
                    durationMs = parseDuration(childText(entry, "itunes:duration")),
                    published = childText(entry, "published").ifBlank { childText(entry, "updated") },
                    description = cleanText(childText(entry, "summary").ifBlank { childText(entry, "content") }),
                    artwork = artwork
                )
            )
        }
        return Show(feedUrl, title, author, artwork, description) to episodes
    }

    private fun episodeId(feedUrl: String, guid: String): String = "ep:" + sha1(feedUrl + "|" + guid)

    // ── DOM helpers ─────────────────────────────────────────────────────────────

    private fun elements(parent: Element, name: String): List<Element> {
        val out = ArrayList<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val node = nodes.item(i)
            if (node.nodeType == Node.ELEMENT_NODE && nameMatches(node as Element, name)) out.add(node)
        }
        if (out.isNotEmpty()) return out
        // Some feeds wrap items in nested sections: fall back to a deep search.
        val deep = parent.getElementsByTagName("*")
        for (i in 0 until deep.length) {
            val node = deep.item(i) as? Element ?: continue
            if (nameMatches(node, name)) out.add(node)
        }
        return out
    }

    private fun firstElement(parent: Element?, name: String): Element? =
        if (parent == null) null else elements(parent, name).firstOrNull()

    private fun nameMatches(node: Element, name: String): Boolean {
        val nodeName = node.nodeName.orEmpty()
        if (nodeName.equals(name, true)) return true
        return nodeName.substringAfterLast(':').equals(name.substringAfterLast(':'), true)
    }

    private fun childText(parent: Element?, name: String): String = firstElement(parent, name)?.textContent?.trim().orEmpty()

    private fun attrOf(element: Element?, name: String): String {
        if (element == null) return ""
        val value = element.getAttribute(name)
        if (!value.isNullOrBlank()) return value
        val attrs = element.attributes ?: return ""
        for (i in 0 until attrs.length) {
            val attr = attrs.item(i) as? org.w3c.dom.Attr ?: continue
            if (attr.name.substringAfterLast(':').equals(name, true)) return attr.value.orEmpty()
        }
        return ""
    }

    private fun cleanText(html: String): String =
        html.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim().take(2000)

    private fun hostOf(url: String): String = runCatching { URL(url).host }.getOrDefault("Podcast")

    private fun parseDuration(raw: String): Long {
        val text = raw.trim()
        if (text.isEmpty()) return 0L
        if (text.all { it.isDigit() }) return (text.toLongOrNull() ?: 0L) * 1000L
        val parts = text.split(":").mapNotNull { it.trim().toLongOrNull() }
        return when (parts.size) {
            2 -> (parts[0] * 60L + parts[1]) * 1000L
            3 -> (parts[0] * 3600L + parts[1] * 60L + parts[2]) * 1000L
            else -> 0L
        }
    }

    fun localeKey(text: String): String = text.lowercase(Locale.ROOT).trim()
}
