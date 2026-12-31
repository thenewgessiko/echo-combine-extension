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
    fun longEpisodesAllowBoundedAdvertisingDurationDifferences() {
        val duration = 7_234_000L // 2h 00m 34s
        val trace = mutableListOf<String>()
        val matched = PodcastResolver.parseEpisode(
            feed(item(duration = "2:02:00")).toByteArray(), "Example Show", "A conversation", duration
        ) { trace.add(it) }
        assertNotNull(matched)
        assertTrue(trace.any { it.contains("deltaMs=86000") && it.contains("accepted=true") })
        assertEquals(180_000L, PodcastResolver.durationTolerance(duration))
        assertEquals(30_000L, PodcastResolver.durationTolerance(120_000L))
        assertEquals(45_000L, PodcastResolver.durationTolerance(1_800_000L))
        // A materially different recording and shorter episodes still fail.
        assertNull(PodcastResolver.parseEpisode(feed(item(duration = "2:04:00")).toByteArray(),
            "Example Show", "A conversation", duration))
        assertNull(PodcastResolver.parseEpisode(feed(item(duration = "2:31")).toByteArray(),
            "Example Show", "A conversation", 120_000L))
        assertNull(PodcastResolver.parseEpisode(feed(item(title = "Other episode", duration = "2:02:00")).toByteArray(),
            "Example Show", "A conversation", duration))
        assertNull(PodcastResolver.parseEpisode(feed(item(duration = "2:02:00") +
            item(duration = "2:01:00", url = "https://publisher.example/other.mp3")).toByteArray(),
            "Example Show", "A conversation", duration))
    }

    @Test
    fun diagnosticTraceDistinguishesDurationAndMissingTitlesWithoutExposingUrls() {
        val trace = mutableListOf<String>()
        assertNull(PodcastResolver.parseEpisode(feed(item(duration = "0:20")).toByteArray(),
            "Example Show", "A conversation", 120_000L) { trace.add(it) })
        assertTrue(trace.any { it.contains("reason=duration") })
        trace.clear()
        assertNull(PodcastResolver.parseEpisode(feed(item()).toByteArray(),
            "Example Show", "Other title", 120_000L) { trace.add(it) })
        assertTrue(trace.any { it.contains("reason=episode_title") })
        assertTrue(trace.none { it.contains("publisher.example") })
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
