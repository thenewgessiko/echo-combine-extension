package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Track
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PodcastResolverTest {
    private val directory = """{"results":[{"collectionName":"Example Show","feedUrl":"https://publisher.example/feed.xml"},{"collectionName":"Different Show","feedUrl":"https://other.example/feed.xml"}]}"""
    private fun feed(items: String, show: String = "Example Show") = """<rss xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel><title>$show</title>$items</channel></rss>"""
    private fun item(title: String = "A conversation", duration: String = "2:03",
                     url: String = "https://publisher.example/episode.mp3", mime: String = "audio/mpeg") =
        """<item><title>$title</title><itunes:duration>$duration</itunes:duration><enclosure url="$url" type="$mime"/></item>"""

    @Test
    fun matchesOnlyExactShowEpisodeAndCompatibleDuration() {
        val result = PodcastResolver.parseEpisode(feed(item()).toByteArray(), "Example Show", "A conversation", 120000L)
        assertEquals("https://publisher.example/episode.mp3", result?.audioUrl)
        assertNull(PodcastResolver.parseEpisode(feed(item(), "Other Show").toByteArray(), "Example Show", "A conversation", 120000L))
        assertNull(PodcastResolver.parseEpisode(feed(item("A conversation trailer")).toByteArray(), "Example Show", "A conversation", 120000L))
        assertNull(PodcastResolver.parseEpisode(feed(item(duration = "0:20")).toByteArray(), "Example Show", "A conversation", 120000L))
        assertNull(PodcastResolver.parseEpisode(feed(item(mime = "video/mp4")).toByteArray(), "Example Show", "A conversation", 120000L))
        assertNull(PodcastResolver.parseEpisode(feed(item(url = "http://publisher.example/episode.mp3")).toByteArray(), "Example Show", "A conversation", 120000L))
        assertNull(PodcastResolver.parseEpisode(feed(item() + item(url = "https://publisher.example/other.mp3")).toByteArray(), "Example Show", "A conversation", 120000L))
    }

    @Test
    fun rejectsDtdWithoutReadingExternalEntity() {
        val xml = """<!DOCTYPE rss [<!ENTITY x SYSTEM "file:///etc/passwd">]>""" + feed(item())
        assertNull(PodcastResolver.parseEpisode(xml.toByteArray(), "Example Show", "A conversation", 120000L))
    }

    @Test
    fun cachesVerifiedFeedButFetchesFreshEpisodeMetadata() = runTest {
        var directoryCalls = 0
        var feedCalls = 0
        val resolver = PodcastResolver(request = { url, _ ->
            when {
                url.startsWith("https://itunes.apple.com/") -> { directoryCalls++; directory.toByteArray() }
                url == "https://publisher.example/feed.xml" -> {
                    feedCalls++
                    feed(item(url = "https://publisher.example/episode-$feedCalls.mp3")).toByteArray()
                }
                else -> error("Unexpected request")
            }
        })
        val track = Track("spotify:episode:test", "A conversation", duration = 120000L,
            album = Album("spotify:show:example", "Example Show"))
        assertEquals("https://publisher.example/episode-1.mp3", resolver.resolve(track)?.audioUrl)
        assertEquals("https://publisher.example/episode-2.mp3", resolver.resolve(track)?.audioUrl)
        assertEquals(1, directoryCalls)
        assertEquals(2, feedCalls)
    }
}
