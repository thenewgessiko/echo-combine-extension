package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.models.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.w3c.dom.Element
import org.xml.sax.SAXException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.abs

internal data class PodcastResolution(val audioUrl: String)

internal fun isPodcastTrack(track: Track): Boolean =
    track.type == Track.Type.Podcast ||
        track.id.startsWith("spotify:episode:", ignoreCase = true) ||
        track.album?.type == dev.brahmkshatriya.echo.common.models.Album.Type.Show

// No access to private feeds or restricted media. Only public HTTPS RSS directories
// and publisher-declared audio enclosures. No credentials or audio bytes are fetched.
internal class PodcastResolver(
    private val request: suspend (String, Int) -> ByteArray = ::fetchPublic,
    private val now: () -> Long = System::nanoTime
) {
    private data class CachedFeed(val url: String, val timestamp: Long)
    private val feeds = LinkedHashMap<String, CachedFeed>(32, 0.75f, true)

    suspend fun resolve(track: Track, trace: (String) -> Unit = {}): PodcastResolution? {
        val show = track.album?.title?.takeIf { it.isNotBlank() }
            ?: track.artists.firstOrNull()?.name?.takeIf { it.isNotBlank() }
            ?: return null
        if (normalize(show).isBlank() || normalize(track.title).isBlank()) return null
        val country = Locale.getDefault().country.uppercase(Locale.ROOT).takeIf { it.matches(Regex("[A-Z]{2}")) } ?: "US"
        val key = "${normalize(show)}:$country"
        val cached = synchronized(feeds) {
            feeds[key]?.takeIf { now() - it.timestamp < 600_000_000_000L }?.url
        }
        val tried = linkedSetOf<String>()
        suspend fun inspect(feed: String): PodcastResolution? {
            if (!safeHttps(feed) || !tried.add(feed)) return null
            trace("podcast FEED_START provider=rss")
            return attempt({ err ->
                trace("podcast FEED_ERROR provider=rss type=${err.javaClass.simpleName}")
            }) {
                val bytes = request(feed, 4_000_000)
                val result = parseEpisode(bytes, show, track.title, track.duration, trace)
                if (result != null) {
                    synchronized(feeds) {
                        feeds[key] = CachedFeed(feed, now())
                        while (feeds.size > 64) feeds.remove(feeds.keys.first())
                    }
                }
                result
            }
        }
        if (cached != null) {
            trace("podcast CACHE_HIT")
            inspect(cached)?.let { return it }
            synchronized(feeds) { if (feeds[key]?.url == cached) feeds.remove(key) }
        }
        trace("podcast DIRECTORY_START provider=apple")
        for (region in listOf(country, "US").distinct()) {
            val url = "https://itunes.apple.com/search?media=podcast&entity=podcast&limit=12&country=$region&term=" +
                URLEncoder.encode(show, StandardCharsets.UTF_8.name())
            val candidates = attempt({ err ->
                trace("podcast DIRECTORY_ERROR provider=apple type=${err.javaClass.simpleName}")
            }) { directoryFeeds(request(url, 512_000), show) }.orEmpty()
            trace("podcast DIRECTORY_RESULT provider=apple candidates=${candidates.size}")
            for (feed in candidates.take(3)) {
                inspect(feed)?.let { return it }
            }
        }
        return null
    }

    private suspend fun <T> attempt(onFailure: (Exception) -> Unit, block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        onFailure(error)
        null
    }

    companion object {
        internal fun normalize(value: String): String =
            Normalizer.normalize(value, Normalizer.Form.NFKC)
                .lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

        internal fun directoryFeeds(bytes: ByteArray, show: String): List<String> {
            val result = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject ?: return emptyList()
            val rows = result["results"] as? JsonArray ?: return emptyList()
            fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.content.orEmpty()
            return rows.filterIsInstance<JsonObject>()
                .filter { normalize(it.string("collectionName")) == normalize(show) || normalize(it.string("trackName")) == normalize(show) }
                .map { it.string("feedUrl") }.filter(::safeHttps).distinct()
        }

        private fun Element.children(name: String): List<Element> =
            (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
                .filter { it.tagName.substringAfter(':').equals(name, true) }

        private fun Element.value(name: String): String = children(name).firstOrNull()?.textContent?.trim().orEmpty()

        internal fun parseDuration(value: String): Long? {
            val parts = value.trim().split(':')
            if (parts.size !in 1..3) return null
            val nums = parts.map { it.toLongOrNull() ?: return null }
            if (nums.any { it < 0 || it > 1_000_000 } || nums.drop(1).any { it >= 60 }) return null
            return nums.fold(0L) { total, n -> total * 60 + n }.times(1000)
        }

        // Longer podcast episodes may differ across platforms due to inserted ads.
        // Keep the 30s floor, allow 2.5% for long episodes, and cap at 3 minutes.
        internal fun durationTolerance(duration: Long): Long =
            (duration / 40L).coerceIn(30_000L, 180_000L)

        internal fun parseEpisode(
            bytes: ByteArray, show: String, title: String, duration: Long?,
            trace: (String) -> Unit = {}
        ): PodcastResolution? {
            // Reject DTDs up front and disallow external entity resolution on all runtimes.
            if (bytes.size > 4_000_000 || bytes.toString(Charsets.UTF_8).replace("\u0000", "").contains("<!DOCTYPE", true)) {
                trace("podcast FEED_REJECT provider=rss reason=unsafe_or_large")
                return null
            }
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                isExpandEntityReferences = false
                for (feature in listOf(
                    "http://xml.org/sax/features/external-general-entities",
                    "http://xml.org/sax/features/external-parameter-entities",
                    "http://apache.org/xml/features/nonvalidating/load-external-dtd"
                )) runCatching { setFeature(feature, false) }
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            }
            val builder = factory.newDocumentBuilder()
            builder.setEntityResolver { _, _ -> throw SAXException("External entities disabled") }
            val doc = builder.parse(ByteArrayInputStream(bytes))
            val channel = doc.documentElement.takeIf { it.tagName.equals("rss", true) }
                ?.children("channel")?.singleOrNull()
            if (channel == null) {
                trace("podcast FEED_REJECT provider=rss reason=not_rss")
                return null
            }
            if (normalize(channel.value("title")) != normalize(show)) {
                trace("podcast FEED_REJECT provider=rss reason=show_title")
                return null
            }
            val items = channel.children("item")
            val titleMatches = items.filter { normalize(it.value("title")) == normalize(title) }
            trace("podcast FEED_MATCH provider=rss items=${items.size} exactTitles=${titleMatches.size}")
            if (titleMatches.isEmpty()) {
                trace("podcast FEED_REJECT provider=rss reason=episode_title")
                return null
            }
            val matches = titleMatches.mapNotNull { item ->
                val actual = parseDuration(item.value("duration"))
                if (duration != null && duration > 0) {
                    if (actual == null) {
                        trace("podcast FEED_REJECT provider=rss reason=duration_missing")
                        return@mapNotNull null
                    }
                    val delta = abs(actual - duration)
                    val tolerance = durationTolerance(duration)
                    trace("podcast DURATION provider=rss deltaMs=$delta toleranceMs=$tolerance accepted=${delta <= tolerance}")
                    if (delta > tolerance) {
                        trace("podcast FEED_REJECT provider=rss reason=duration")
                        return@mapNotNull null
                    }
                }
                val enclosure = item.children("enclosure").firstOrNull {
                    it.getAttribute("type").startsWith("audio/", true) && safeHttps(it.getAttribute("url"))
                }?.getAttribute("url")
                if (enclosure == null) trace("podcast FEED_REJECT provider=rss reason=no_public_audio")
                enclosure
            }.distinct()
            if (matches.size > 1) trace("podcast FEED_REJECT provider=rss reason=ambiguous_episode")
            return matches.singleOrNull()?.let(::PodcastResolution)
        }

        internal fun safeHttps(value: String): Boolean = try {
            val uri = URI(value)
            uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() &&
                uri.rawUserInfo == null && (uri.port == -1 || uri.port == 443) &&
                !uri.host.endsWith(".local", true) && !uri.host.equals("localhost", true)
        } catch (_: Exception) { false }

        private fun publicHost(value: String) {
            require(safeHttps(value)) { "Podcast URL must use public HTTPS" }
            val host = URI(value).host
            require(InetAddress.getAllByName(host).all { ip ->
                val bytes = ip.address
                // IPv4 CGNAT, link-local, private, loopback and IPv6 unique-local.
                val cgn = bytes.size == 4 && (bytes[0].toInt() and 255) == 100 && (bytes[1].toInt() and 192) == 64
                val ula = bytes.size == 16 && (bytes[0].toInt() and 254) == 252
                !ip.isAnyLocalAddress && !ip.isLoopbackAddress && !ip.isLinkLocalAddress &&
                    !ip.isSiteLocalAddress && !ip.isMulticastAddress && !cgn && !ula
            }) { "Podcast URL is not public" }
        }

        internal suspend fun validateAudioUrl(value: String) = withContext(Dispatchers.IO) { publicHost(value) }

        private suspend fun fetchPublic(initial: String, limit: Int): ByteArray = withContext(Dispatchers.IO) {
            var url = initial
            repeat(4) {
                ensureActive()
                publicHost(url)
                val connection = URI(url).toURL().openConnection() as HttpURLConnection
                try {
                    connection.instanceFollowRedirects = false
                    connection.connectTimeout = 2500
                    connection.readTimeout = 2500
                    connection.setRequestProperty("User-Agent", "EchoCombine/Podcast")
                    connection.setRequestProperty("Accept", "application/json, application/rss+xml, application/xml, text/xml")
                    val status = connection.responseCode
                    if (status in 300..399) {
                        val target = connection.getHeaderField("Location") ?: throw IOException("Missing redirect")
                        url = URI(url).resolve(target).toString()
                    } else {
                        if (status !in 200..299) throw IOException("Podcast HTTP $status")
                        connection.inputStream.use { input ->
                            val out = ByteArrayOutputStream()
                            val buffer = ByteArray(8192)
                            while (true) {
                                ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (out.size() + count > limit) throw IOException("Podcast response too large")
                                out.write(buffer, 0, count)
                            }
                            return@withContext out.toByteArray()
                        }
                    }
                } finally { connection.disconnect() }
            }
            throw IOException("Podcast redirect limit")
        }
    }
}
