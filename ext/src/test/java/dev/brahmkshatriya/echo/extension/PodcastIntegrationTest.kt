package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.common.helpers.Page
import dev.brahmkshatriya.echo.common.models.*
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeedData
import dev.brahmkshatriya.echo.extension.podcast.PodcastCatalog
import dev.brahmkshatriya.echo.extension.podcast.PodcastFeeds
import dev.brahmkshatriya.echo.extension.podcast.RssFeed
import dev.brahmkshatriya.echo.extension.podcast.Show
import dev.brahmkshatriya.echo.extension.podcast.Episode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PodcastIntegrationTest {
    private val feed = "https://publisher.example/rss"
    private val audio = "https://cdn.example/episode.mp3"
    private fun episode() = Track(
        id = PodcastCatalog.EPISODE_PREFIX + "sample",
        title = "Episode",
        type = Track.Type.Podcast,
        duration = 120000L,
        extras = mapOf("feed" to feed, "enc" to audio, "mime" to "audio/mpeg")
    )
    private fun combine(storage: MockedSettings = MockedSettings()) = CombineExtension().apply {
        setSettings(storage)
        setMusicExtensions(emptyList())
    }

    @Test
    fun rssEpisodesUsePublisherIdentityAndEnclosureWithoutMatching() {
        val xml = """
            <rss xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" version="2.0">
            <channel><title>Test Show</title><itunes:author>Publisher</itunes:author>
                <item><title>Original</title><guid>ep-1</guid><itunes:duration>2:00:34</itunes:duration>
                    <enclosure url="$audio" type="audio/mpeg" /></item>
                <item><title>Video</title><enclosure url="https://cdn.example/video.mp4" type="video/mp4" /></item>
                <item><title>Local</title><enclosure url="https://127.0.0.1/private.mp3" type="audio/mpeg" /></item>
            </channel></rss>
        """.trimIndent()
        val (show, episodes) = RssFeed.parse(xml, feed)
        assertEquals("Test Show", show.title)
        val ep = episodes.single()
        assertTrue(ep.id.startsWith(PodcastCatalog.EPISODE_PREFIX))
        assertEquals(7234000L, ep.durationMs)
        assertEquals(audio, ep.enclosure)
        val renamed = RssFeed.parse(xml.replace("Original", "New title"), feed).second.single()
        assertEquals(ep.id, renamed.id)
        assertNotEquals(ep.id, RssFeed.parse(xml, "https://other.example/rss").second.single().id)
    }

    @Test
    fun atomShowsAndAudioOnly() {
        val atom = """
            <feed xmlns="http://www.w3.org/2005/Atom"><title>Atom Show</title><author><name>Author</name></author>
                <entry><id>one</id><title>Episode</title>
                    <link rel="enclosure" href="https://cdn.example/video" type="video/mp4"/>
                    <link rel="enclosure" href="$audio" type="audio/mpeg"/></entry>
            </feed>
        """.trimIndent()
        val (show, tracks) = RssFeed.parse(atom, feed)
        assertEquals("Atom Show", show.title)
        assertEquals("Author", show.author)
        assertEquals(audio, tracks.single().enclosure)
    }

    @Test
    fun rejectsUnsafeXmlAndUrls() {
        assertFalse(RssFeed.safeHttps("http://publisher.example/rss"))
        assertFalse(RssFeed.safeHttps("https://user:password@publisher.example/rss"))
        assertFalse(RssFeed.safeHttps("https://localhost/rss"))
        try {
            RssFeed.parse("<!DOCTYPE rss [<!ENTITY x SYSTEM 'file:///etc/passwd'>]><rss>&x;</rss>", feed)
            fail("DOCTYPE must be rejected")
        } catch (_: IllegalArgumentException) {}
    }

    @Test
    fun nativeTrackDoesNotRequireAnyMetadataOrMusicProvider() = runTest {
        val client = combine()
        val original = episode()
        val loaded = client.loadTrack(original, false)
        assertEquals(original.id, loaded.id)
        assertEquals(original.title, loaded.title)
        assertEquals(original.duration, loaded.duration)
        val stream = loaded.servers.single()
        assertTrue(PodcastCatalog.isStream(stream))
        assertEquals("podcast_rss", stream.extras["stream_ext_id"])
        assertEquals(audio, stream.extras["url"])
    }

    @Test
    fun oldSpotifyPodcastCannotEnterMusicDiscovery() = runTest {
        val client = combine()
        try {
            client.loadTrack(Track("spotify:episode:test", "Old episode"), false)
            fail("Spotify episode should be rejected before discovery")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("RSS Podcast tab"))
        }
        assertNull(client.loadFeed(Track("spotify:episode:test", "Old episode")))
    }

    @Test
    fun followsAndFavoritesAreLocalAndPersistAcrossInstances() = runTest {
        val storage = MockedSettings()
        val one = combine(storage)
        val show = Playlist(RssFeed.showId(feed), "Test Show", isEditable = false,
            extras = mapOf("feed" to feed, "showTitle" to "Test Show"))
        one.followItem(show, true)
        one.likeItem(episode(), true)
        val two = combine(storage)
        assertTrue(two.isFollowing(show))
        assertTrue(two.isItemSaved(show))
        assertTrue(two.isItemLiked(episode()))
        val favorites = Playlist(PodcastCatalog.FAVORITES_ID, "Saved", isEditable = false)
        assertEquals(listOf(episode().id), two.loadTracks(favorites).getPagedData(null).pagedData.loadAll().map { it.id })
        two.saveToLibrary(episode(), false)
        two.followItem(show, false)
        assertFalse(one.isItemLiked(episode()))
        assertFalse(one.isFollowing(show))
    }

    @Test
    fun filtersPodcastItemsTabsAndMoreWhileKeepingSongsAndPaging() = runTest {
        val song = Track("spotify:track:music", "Song")
        val other = Track("spotify:track:other", "Other")
        val old = Track("spotify:episode:old", "Old podcast")
        val show = Album("spotify:show:old", "Old show", type = Album.Type.Show)
        val more = listOf<Shelf>(Shelf.Item(old), Shelf.Item(other)).toFeed()
        val first = Shelf.Lists.Items("results", "Results", listOf(song, old, show), more = more)
        val base = Feed(listOf(Tab("", "All"), Tab("TRACKS", "Tracks"), Tab("EPISODES", "Episodes"))) {
            PagedData.Continuous<Shelf> { next ->
                if (next == null) Page(listOf(first), "next")
                else Page(listOf(Shelf.Item(old), Shelf.Item(other)), null)
            }.toFeedData()
        }
        var podcastCalls = 0
        val rss = Shelf.Lists.Items("rss", "Podcast", listOf(Playlist(RssFeed.showId(feed), "Native", false)))
        val wrapped = PodcastFeeds.merge(base, enabled = true, search = true) {
            podcastCalls++
            listOf(rss)
        }
        assertEquals(listOf("", "TRACKS", PodcastFeeds.SEARCH_TAB), wrapped.tabs.map { it.id })
        val data = wrapped.getPagedData(wrapped.tabs.first()).pagedData
        val page1 = data.loadPage(null)
        assertEquals(0, podcastCalls)
        val kept = page1.data.single() as Shelf.Lists.Items
        assertEquals(listOf(song), kept.list)
        assertEquals(listOf(Shelf.Item(other)), kept.more!!.getPagedData(null).pagedData.loadAll())
        val page2 = data.loadPage(page1.continuation)
        assertEquals(listOf(Shelf.Item(other)), page2.data)
        val page3 = data.loadPage(page2.continuation)
        assertEquals(listOf(rss), page3.data)
        assertEquals(1, podcastCalls)
        val dedicated = wrapped.getPagedData(wrapped.tabs.last()).pagedData.loadAll()
        assertEquals(listOf(rss), dedicated)
    }

    @Test
    fun homeReplacesSpotifyPodcastTabInPlaceAndUsesOnlyRssWhenSelected() = runTest {
        val all = Tab("all", "All")
        val music = Tab("music", "Music")
        val oldPodcast = Tab("podcasts", "Podcasts")
        val other = Tab("new", "New")
        val song = Shelf.Item(Track("spotify:track:music", "Song"))
        val oldEpisode = Shelf.Item(Track("spotify:episode:old", "Old podcast"))
        val rss = Shelf.Item(Playlist(RssFeed.showId(feed), "RSS show", false))
        val requestedTabs = mutableListOf<String?>()
        val base = Feed(listOf(all, music, oldPodcast, other)) { tab ->
            requestedTabs += tab?.id
            listOf<Shelf>(song, oldEpisode).toFeedData()
        }
        var rssCalls = 0
        val wrapped = PodcastFeeds.merge(base, enabled = true, home = true) {
            rssCalls++
            listOf(rss)
        }
        assertEquals(listOf("all", "music", PodcastFeeds.HOME_TAB, "new"), wrapped.tabs.map { it.id })
        val homeTab = wrapped.tabs.single { it.id == PodcastFeeds.HOME_TAB }
        assertEquals("Podcast", homeTab.title)
        assertEquals(listOf(rss), wrapped.getPagedData(homeTab).pagedData.loadAll())
        assertTrue(requestedTabs.isEmpty())
        assertEquals(1, rssCalls)
        assertEquals(listOf(song), wrapped.getPagedData(music).pagedData.loadAll())
        assertEquals(listOf("music"), requestedTabs)
        assertEquals(1, rssCalls)
        val disabled = PodcastFeeds.merge(base, enabled = false, home = true) { error("RSS disabled") }
        assertSame(base, disabled)
        assertEquals(listOf("all", "music", "podcasts", "new"), disabled.tabs.map { it.id })
        assertEquals(listOf(song, oldEpisode), disabled.getPagedData(oldPodcast).pagedData.loadAll())
    }

    @Test
    fun homeWithoutProviderTabsKeepsAnAllPageAndAddsPodcast() = runTest {
        val song = Shelf.Item(Track("spotify:track:music", "Song"))
        val rss = Shelf.Item(Playlist(RssFeed.showId(feed), "RSS show", false))
        val base = Feed(emptyList()) { listOf<Shelf>(song).toFeedData() }
        val wrapped = PodcastFeeds.merge(base, enabled = true, home = true) { listOf(rss) }
        assertEquals(2, wrapped.tabs.size)
        assertEquals(PodcastFeeds.HOME_TAB, wrapped.tabs.last().id)
        assertEquals(listOf(song, rss), wrapped.getPagedData(wrapped.tabs.first()).pagedData.loadAll())
        assertEquals(listOf(rss), wrapped.getPagedData(wrapped.tabs.last()).pagedData.loadAll())
    }

    @Test
    fun dedicatedPodcastHomeProducesNativeVerticalEpisodeRowsBeforeShowShelves() = runTest {
        val catalog = PodcastCatalog()
        val shows = (1..10).map { i ->
            Show("https://publisher$i.example/rss", "Show $i", "Publisher",
                "https://publisher$i.example/cover.jpg", "")
        }
        val requests = mutableListOf<String>()
        val rows = catalog.buildEpisodeHome(listOf(shows.first()), shows) { url ->
            requests += url
            if (url == shows[1].feedUrl) error("Unavailable feed")
            val show = shows.single { it.feedUrl == url }
            val episode = Episode(PodcastCatalog.EPISODE_PREFIX + show.title, "Latest " + show.title,
                audio, "audio/mpeg", 120000, "", "", "")
            show to listOf(episode, episode.copy(id = episode.id + "older", title = "Older episode"))
        }
        assertEquals(8, requests.distinct().size)
        val tracks = rows.takeWhile { it is Shelf.Item }.map { (it as Shelf.Item).media as Track }
        assertEquals(7, tracks.size)
        assertEquals("Latest Show 1", tracks.first().title)
        assertEquals("02:00", tracks.first().subtitle)
        assertTrue(tracks.all { it.type == Track.Type.Podcast && it.cover != null })
        assertTrue(tracks.all { PodcastCatalog.isEpisode(it) && PodcastCatalog.isStream(it.servers.single()) })
        assertTrue(rows.drop(tracks.size).all { it is Shelf.Lists.Items })
    }

    @Test
    fun dedicatedHomeOnlyLoadsEpisodesWhenPodcastTabIsSelected() = runTest {
        val all = Tab("all", "All")
        val music = Tab("music", "Music")
        val podcast = Tab("podcasts", "Podcasts")
        val song = Shelf.Item(Track("spotify:track:song", "Song"))
        val show = Shelf.Item(Playlist(RssFeed.showId(feed), "Show", false))
        val row = Shelf.Item(episode())
        var episodesLoaded = 0
        var chartsLoaded = 0
        val base = Feed(listOf(all, music, podcast)) { listOf<Shelf>(song).toFeedData() }
        val wrapped = PodcastFeeds.merge(base, enabled = true, home = true,
            homeExtra = { episodesLoaded++; listOf(row) }) {
            chartsLoaded++
            listOf(show)
        }
        assertEquals(listOf(song, show), wrapped.getPagedData(all).pagedData.loadAll())
        assertEquals(listOf(song), wrapped.getPagedData(music).pagedData.loadAll())
        assertEquals(0, episodesLoaded)
        assertEquals(1, chartsLoaded)
        val data = wrapped.getPagedData(wrapped.tabs.single { it.id == PodcastFeeds.HOME_TAB })
        assertEquals(Feed.Buttons.EMPTY, data.buttons)
        assertEquals(listOf(row), data.pagedData.loadAll())
        assertEquals(1, episodesLoaded)
        assertEquals(1, chartsLoaded)
    }

    @Test
    fun disabledRssRestoresOriginalSearchAndLibraryWithoutLoadingRss() = runTest {
        val originalEpisode = Shelf.Item(Track("spotify:episode:test", "Native episode", type = Track.Type.Podcast))
        val providerShow = Shelf.Item(Album("spotify:show:original", "Native show", type = Album.Type.Show))
        val original = Feed(listOf(Tab("all", "All"), Tab("podcasts", "Podcasts"))) {
            listOf<Shelf>(originalEpisode, providerShow).toFeedData()
        }
        for (search in listOf(false, true)) {
            val result = PodcastFeeds.merge(original, enabled = false, search = search) {
                error("Disabled RSS must never load")
            }
            assertSame(original, result)
            assertEquals(listOf(originalEpisode, providerShow), result.getPagedData(result.tabs.last()).pagedData.loadAll())
        }
    }
}
