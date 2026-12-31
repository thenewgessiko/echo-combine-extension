package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.MusicExtension
import dev.brahmkshatriya.echo.common.clients.ExtensionClient
import dev.brahmkshatriya.echo.common.clients.SearchFeedClient
import dev.brahmkshatriya.echo.common.clients.TrackClient
import dev.brahmkshatriya.echo.common.helpers.Injectable
import dev.brahmkshatriya.echo.common.models.*
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ExtensionUnitTest {
    private fun track(title: String = "Evil Deeds", artist: String = "Eminem", id: String = title) =
        Track(id, title, artists = listOf(Artist(artist, artist)))

    private open class Provider(var results: List<Track> = emptyList()) : ExtensionClient, TrackClient, SearchFeedClient {
        override suspend fun getSettingItems() = emptyList<dev.brahmkshatriya.echo.common.settings.Setting>()
        override fun setSettings(settings: dev.brahmkshatriya.echo.common.settings.Settings) {}

        var streamLoads = 0
        var searches = 0
        var lastQuery: String? = null
        var loadFailure: Exception? = null
        var trackLoads = 0
        var searchFailure: Exception? = null
        var mediaFailure: Exception? = null
        var searchFeed: Feed<Shelf>? = null
        var streams: List<Streamable>? = null
        var unplayableIds = emptySet<String>()
        var beforeSearch: suspend () -> Unit = {}
        var loadedStreamable: Streamable? = null
        var download: Boolean? = null

        override suspend fun loadSearchFeed(query: String): Feed<Shelf> {
            searches++
            lastQuery = query
            beforeSearch()
            searchFailure?.let { throw it }
            searchFeed?.let { return it }
            return listOf<Shelf>(Shelf.Lists.Tracks("results", "Results", results)).toFeed()
        }

        override suspend fun loadTrack(track: Track, isDownload: Boolean): Track {
            trackLoads++
            download = isDownload
            loadFailure?.let { throw it }
            if (track.id in unplayableIds) return track.copy(streamables = emptyList())
            return track.copy(streamables = streams ?: listOf(Streamable.server(track.id, 100, extras = mapOf("token" to "original"))))
        }

        override suspend fun loadStreamableMedia(streamable: Streamable, isDownload: Boolean): Streamable.Media {
            streamLoads++
            loadedStreamable = streamable
            download = isDownload
            mediaFailure?.let { throw it }
            return Streamable.Media.Server(listOf(Streamable.Source.Http(NetworkRequest("https://test/${streamable.id}"))), false)
        }

        override suspend fun loadFeed(track: Track): Feed<Shelf>? = null
    }

    private class AlbumProvider : Provider(), dev.brahmkshatriya.echo.common.clients.AlbumClient {
        val opened = mutableListOf<String>()
        var tracks = emptyList<Track>()
        override suspend fun loadAlbum(album: Album): Album {
            opened.add(album.id)
            delay(1500)
            return album
        }
        override suspend fun loadTracks(album: Album): Feed<Track> = tracks.toFeed()
        override suspend fun loadFeed(album: Album): Feed<Shelf>? = null
    }

    @Test
    fun providerArtistAliasTriggersTargetedSearchWithoutRelaxingIdentity() = runTest {
        val wanted = track("Signal(《動畫劇》片頭曲)", "HongMaoBAND").copy(duration = 180000L)
        val native = track("Signal", "红猫BAND", "correct").copy(duration = 180000L)
        for (priority in listOf(true, false)) {
            val queries = mutableListOf<String>()
            val provider = Provider().apply {
                beforeSearch = {
                    queries.add(lastQuery.orEmpty())
                    results = when (lastQuery) {
                        "Signal HongMaoBAND" -> listOf(
                            track("Other", "绿猫BAND", "similar"),
                            track("Other", "红猫BAND", "other")
                        )
                        "Signal 红猫BAND" -> listOf(
                            native.copy(id = "wrongLength", duration = 184000L),
                            native.copy(id = "wrongVersion", title = "Signal (Live)"),
                            native.copy(id = "wrongArtist", artists = listOf(Artist("wrong", "绿猫BAND"))),
                            native
                        )
                        else -> emptyList()
                    }
                }
            }
            val client = combine(settings(priority), "metadata" to Provider(), "audio" to provider)
            assertEquals("correct", client.loadTrack(wanted, false).servers.single().id)
            assertEquals(listOf("Signal HongMaoBAND", "Signal 红猫BAND"), queries)
            assertEquals(1, provider.trackLoads)
        }
    }

    @Test
    fun localizedAlbumTitleIsRankedAndOpenedBeforeBroadQueries() = runTest {
        val wanted = track("Signal(《動畫劇》片頭曲)", "HongMaoBAND").copy(
            duration = 180000L, album = Album("source", "《動畫劇》原聲帶"))
        val provider = AlbumProvider().apply {
            searchFeed = listOf<Shelf>(
                Shelf.Lists.Items("albums", "Albums", listOf(Album("localized", "《动画剧》原声带")))
            ).toFeed()
            tracks = listOf(track("Signal", "红猫BAND", "correct").copy(duration = 180000L))
        }
        val client = combine(settings(), "metadata" to Provider(), "audio" to provider)
        assertEquals("correct", client.loadTrack(wanted, false).servers.single().id)
        assertEquals(listOf("localized"), provider.opened)
        assertEquals(1, provider.searches)
    }

    @Test
    fun fullMixedNameAndSimplifiedCreditsInBothModes() = runTest {
        val wanted = track("VORTEX(《時光代理人第二季》動畫片頭曲)", "BaishaJAWS").copy(duration = 249048L)
        val simplified = "VORTEX(《时光代理人第二季》动画片头曲)"
        val hit = track(simplified, "白鲨JAWS", "verified").copy(duration = 249000L)
        for (priority in listOf(true, false)) {
            val provider = Provider().apply {
                beforeSearch = {
                    results = if (lastQuery == simplified) listOf(
                        track(simplified, "黑猫JAWS", "wrong").copy(duration = 249000L),
                        hit.copy(id = "long", duration = 254000L),
                        hit.copy(id = "live", title = "VORTEX (Live)"),
                        hit
                    ) else emptyList()
                }
            }
            val client = combine(settings(priority), "metadata" to Provider(), "audio" to provider)
            repeat(2) { assertEquals("verified", client.loadTrack(wanted, false).servers.single().id) }
            assertEquals(2, provider.searches)
        }
    }

    @Test
    fun romanizationIsGeneralAndRequiresTheEntireName() = runTest {
        val wanted = track("Moon", "HongMaoBAND").copy(duration = 180000L)
        val other = track("Moon", "红猫BAND", "cat").copy(duration = 180001L)
        val audio = Provider(listOf(other))
        val client = combine(settings(), "metadata" to Provider(), "audio" to audio)
        assertTrue(client.loadTrack(track("Moon", "GreenBAND").copy(duration = 180000L), false).servers.isEmpty())
        assertEquals("cat", client.loadTrack(wanted, false).servers.single().id)
        val reverse = combine(settings(), "metadata" to Provider(), "audio" to Provider(listOf(wanted)))
        assertEquals("Moon", reverse.loadTrack(other, false).servers.single().id)
    }

    @Test
    fun traditionalAndSimplifiedTitlesKeepArtistAndVersionChecks() = runTest {
        val wanted = track("藍色夢境", "Singer").copy(duration = 180000L)
        val hit = track("蓝色梦境", "Singer", "same").copy(duration = 180001L)
        val audio = Provider().apply {
            beforeSearch = {
                results = if (lastQuery == "蓝色梦境 Singer") listOf(
                    hit.copy(id = "wrongArtist", artists = listOf(Artist("wrong", "Other"))),
                    hit.copy(id = "wrongLength", duration = 185000L),
                    hit.copy(id = "remix", title = "蓝色梦境 Remix"),
                    hit
                ) else emptyList()
            }
        }
        val client = combine(settings(), "metadata" to Provider(), "audio" to audio)
        assertEquals("same", client.loadTrack(wanted, false).servers.single().id)
        assertEquals(2, audio.searches)
    }

    @Test
    fun latinOnlySearchAndTitleRulesStayUnchanged() = runTest {
        val wanted = track("Luce - Serie Opening Theme", "Artista").copy(duration = 200000L)
        val queries = mutableListOf<String>()
        val audio = Provider(listOf(track("Luce", "Artista").copy(duration = 200000L))).apply {
            beforeSearch = { queries.add(lastQuery.orEmpty()) }
        }
        val client = combine(settings(), "metadata" to Provider(), "audio" to audio)
        assertTrue(client.loadTrack(wanted, false).servers.isEmpty())
        assertEquals(listOf("Luce - Serie Opening Theme Artista", "Luce - Serie Opening Theme",
            "Artista", "Luce"), queries)
        assertEquals(0, audio.trackLoads)
        audio.results = listOf(wanted.copy(id = "exact"))
        assertEquals("exact", client.loadTrack(wanted, false).servers.single().id)
    }

    @Test
    fun bilingualArtistsAndThemeCreditsWithoutIsrc() = runTest {
        for (priority in listOf(true, false)) {
            for ((title, artist, other) in listOf(
                Triple("VORTEX(《時光代理人第二季》動畫片頭曲)", "BaishaJAWS", "白鲨BaishaJAWS"),
                Triple("Tomorrow（アニメ主題歌）", "Singer", "Singer (歌手)"),
                Triple("Night [드라마 엔딩]", "가수 Singer", "Singer"),
                Triple("Luce - アニメ Opening Theme", "Artista", "Artista")
            )) {
                val wanted = track(title, artist).copy(duration = 249048L)
                val short = title.takeWhile { it.isLetter() }
                val result = track(short, other, "right").copy(duration = 250000L)
                val provider = Provider().apply {
                    beforeSearch = { results = if (lastQuery == "$short $artist") listOf(result) else emptyList() }
                }
                val client = combine(settings(priority), "metadata" to Provider(), "audio" to provider)
                repeat(2) { assertEquals("right", client.loadTrack(wanted, false).servers.single().id) }
                assertEquals(1, provider.searches)
            }
        }
    }

    @Test
    fun localizedNamesRequireIndependentEvidence() = runTest {
        val wanted = track("Signal(《劇》動畫片頭曲)", "Singer").copy(duration = 200000L)
        val hit = track("Signal", "歌手Singer", "hit").copy(duration = 200000L)
        val audio = Provider(listOf(
            hit.copy(duration = null), hit.copy(duration = 203001L),
            hit.copy(title = "Signal (Live)"), hit.copy(title = "Signal (Remix)"),
            hit.copy(title = "Signal (Other subtitle)"), hit.copy(title = "Signals"),
            track("Signal", "歌手SingerFan").copy(duration = 200000L),
            track("Signal", "歌手Singer & Other").copy(duration = 200000L)
        ))
        val client = combine(settings(), "metadata" to Provider(), "audio" to audio)
        assertTrue(client.loadTrack(wanted, false).servers.isEmpty())
        audio.results = listOf(hit.copy(isrc = "JPABC2400002"))
        assertTrue(client.loadTrack(wanted.copy(isrc = "JPABC2400001"), false).servers.isEmpty())
        audio.results = listOf(hit.copy(title = "Signal(《剧》动画片头曲)"))
        assertEquals("hit", client.loadTrack(wanted, false).servers.single().id)
        val config = settings().apply { putString(CombineExtension.KEY_STREAM_EXT, "soundcloud") }
        val sc = combine(config, "metadata" to Provider(), "soundcloud" to audio)
        assertTrue(sc.loadTrack(wanted, false).servers.isEmpty())
    }

    // Synthetic recording codes. No external catalog or network needed.
    @Test
    fun classicCanLearnAnAliasDuringConcurrentSearch() = runTest {
        val wanted = track("별빛").copy(isrc = "JPABC2400001", duration = 243000L)
        val localized = wanted.copy(title = "Starlight", id = "verified")
        val audio = Provider(listOf(localized)).apply { beforeSearch = { delay(10L) } }
        val backup = Provider().apply {
            beforeSearch = {
                delay(20L)
                results = if (lastQuery == "Starlight Eminem")
                    listOf(localized.copy(id = "linked", isrc = null)) else emptyList()
            }
        }
        val config = settings(false).apply { putString("stream_extension_1", "backup") }
        val client = combine(config, "metadata" to Provider(), "audio" to audio, "backup" to backup)
        assertEquals(listOf("verified", "linked"), client.loadTrack(wanted, false).servers.map { it.id })
    }

    @Test
    fun localizedTitlesUseArtistLookupAndPreserveRecordingIdentity() = runTest {
        val examples = listOf(
            Triple("誰我為", "Tagatame", "TK from Ling tosite sigure"),
            Triple("カーテンコール", "Curtain Call", "Yuuri"),
            Triple("星空", "Starry Sky", "Artist"),
            Triple("별빛", "Starlight", "Artist"),
            Triple("Sunrise", "日の出", "Artist")
        )
        for ((original, localized, artist) in examples) {
            val wanted = track(original, artist).copy(isrc = "JPABC2400001", duration = 243100L)
            val actual = wanted.copy(id = "right", title = localized, duration = 243000L)
            val provider = Provider().apply {
                beforeSearch = { results = if (lastQuery == artist) listOf(actual) else emptyList() }
            }
            val client = combine(settings(true), "metadata" to Provider(), "audio" to provider)
            assertEquals("right", client.loadTrack(wanted, false).servers.single().id)
            if (original != "Sunrise") assertEquals(2, provider.searches)
            val searches = provider.searches
            assertEquals("right", client.loadTrack(wanted, false).servers.single().id)
            assertEquals(searches, provider.searches)
        }
    }

    @Test
    fun localizedTitlesRejectWeakAndConflictingEvidence() = runTest {
        val wanted = track("カーテンコール", "Yuuri").copy(isrc = "JPABC2400001", duration = 243100L)
        val candidate = wanted.copy(id = "candidate", title = "Curtain Call")
        val audio = Provider(listOf(
            candidate.copy(isrc = null),
            candidate.copy(isrc = "JPABC2400002"),
            candidate.copy(duration = null),
            candidate.copy(duration = 246101L),
            candidate.copy(title = "Curtain Call (Live)"),
            candidate.copy(title = "Curtain Call (Remix)"),
            candidate.copy(artists = listOf(Artist("x", "Someone else")))
        ))
        val client = combine(settings(false), "metadata" to Provider(), "audio" to audio)
        assertTrue(client.loadTrack(wanted, false).servers.isEmpty())
        assertEquals(0, audio.trackLoads)
        audio.results = listOf(candidate)
        assertTrue(client.loadTrack(wanted.copy(title = "カーテンコール ライブ"), false).servers.isEmpty())
    }

    @Test
    fun deferredLookupUsesOnlyVerifiedAlternateTitle() = runTest {
        val wanted = track("誰我為", "TK from Ling tosite sigure")
            .copy(isrc = "JPABC2400001", duration = 269000L)
        val verified = wanted.copy(id = "primary", title = "Tagatame")
        val other = Provider().apply {
            beforeSearch = {
                results = if (lastQuery == "Tagatame TK from Ling tosite sigure") listOf(
                    verified.copy(id = "conflict", isrc = "JPABC2400002"),
                    verified.copy(id = "cover", title = "Tagatame (Cover)", isrc = null),
                    verified.copy(id = "alternate", isrc = null)
                ) else emptyList()
            }
        }
        val config = settings(true).apply { putString("stream_extension_1", "Youtube_music") }
        val client = combine(config, "metadata" to Provider(), "audio" to Provider(listOf(verified)), "Youtube_music" to other)
        val selected = client.loadTrack(wanted, false).servers[1]
        assertEquals(0, other.searches)
        client.loadStreamableMedia(selected, false)
        assertEquals("alternate", other.loadedStreamable?.id)
        assertEquals(1, other.searches)
    }

    @Test
    fun localizedTitleExceptionDoesNotApplyToSoundCloud() = runTest {
        val wanted = track("星空").copy(isrc = "JPABC2400001", duration = 243000L)
        val config = settings(false).apply { putString(CombineExtension.KEY_STREAM_EXT, "soundcloud") }
        val client = combine(config, "metadata" to Provider(),
            "soundcloud" to Provider(listOf(wanted.copy(title = "Starry Sky"))))
        assertTrue(client.loadTrack(wanted, false).servers.isEmpty())
    }

    @Test
    fun isrcTitleVariationNeedsArtistDurationAndCompatibleEdition() = runTest {
        val wanted = track("Midnight").copy(isrc = "USAT22606582", duration = 161219L)
        val variant = wanted.copy(title = "Mid Night", id = "accepted", duration = 164219L)
        val rejected = listOf(
            variant.copy(id = "missing", duration = null),
            variant.copy(id = "long", duration = 164220L),
            variant.copy(id = "unknown", isrc = null),
            variant.copy(id = "different", isrc = "USAT22606583"),
            variant.copy(id = "credit", artists = listOf(Artist("x", "Someone Else"))),
            variant.copy(id = "mix", title = "Mid Night (Remix)"),
            variant.copy(id = "live", title = "Mid Night (Live)"),
            variant.copy(id = "radio", title = "Mid Night (Radio Edit)"),
            variant.copy(id = "other", title = "Another Song")
        )
        for (priority in listOf(false, true)) {
            val provider = Provider(rejected + variant)
            val client = combine(settings(priority), "metadata" to Provider(), "audio" to provider)
            repeat(2) { assertEquals("accepted", client.loadTrack(wanted, false).servers.single().id) }
            assertEquals(1, provider.searches)
        }
    }

    @Test
    fun identicalHashDifferentKeysCanSearchTogether() = runTest {
        val first = track(id = "Aa")
        val second = track(id = "BB")
        assertEquals(first.id.hashCode(), second.id.hashCode())
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        val provider = Provider(listOf(track())).apply {
            beforeSearch = {
                if (searches == 2) ready.complete(Unit)
                ready.await()
            }
        }
        val client = combine(settings(), "metadata" to Provider(), "audio" to provider)
        kotlinx.coroutines.withTimeout(1000L) {
            val a = async { client.loadTrack(first, false) }
            val b = async { client.loadTrack(second, false) }
            assertEquals(1, a.await().servers.size)
            assertEquals(1, b.await().servers.size)
        }
    }

    @Test
    fun duplicateWaitersLeaveClassicSlotsForIndependentTrack() = runTest {
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val provider = Provider(listOf(track(), track("Other"))).apply {
            beforeSearch = {
                if (searches == 1) {
                    started.complete(Unit)
                    release.await()
                }
            }
        }
        val client = combine(settings(), "metadata" to Provider(), "audio" to provider)
        kotlinx.coroutines.withTimeout(1000L) {
            val first = async { client.loadTrack(track(), false) }
            started.await()
            val duplicates = List(4) { async { client.loadTrack(track(), false) } }
            delay(10L)
            assertEquals(1, client.loadTrack(track("Other"), false).servers.size)
            duplicates.first().cancel()
            release.complete(Unit)
            first.await()
            duplicates.drop(1).forEach { it.await() }
            assertEquals(2, provider.searches)
        }
    }

    @Test
    fun manualSwitchTriesTitleBeforeOpeningAlbums() = runTest {
        val wanted = track("Blood In Your Eyes", "Tove Lo", "spotify-id")
            .copy(album = Album("source", "Soundtrack"), duration = 161219L, isrc = "USAT22606582")
        val backup = AlbumProvider().apply {
            beforeSearch = {
                delay(515)
                searchFeed = if (lastQuery == wanted.title) null else listOf<Shelf>(
                    Shelf.Lists.Tracks("tracks", "Tracks", List(112) { track("Other $it") }),
                    Shelf.Lists.Items("albums", "Albums", List(8) { Album("a$it", "Other $it") })
                ).toFeed()
                results = listOf(wanted.copy(id = "exact"))
            }
        }
        val config = settings(true).apply { putString("stream_extension_1", "deezer") }
        val combine = combine(config, "metadata" to Provider(), "audio" to Provider(listOf(wanted)), "deezer" to backup)
        val selected = combine.loadTrack(wanted, false).servers[1]
        kotlinx.coroutines.withTimeout(6000L) { combine.loadStreamableMedia(selected, false) }
        assertEquals(2, backup.searches)
        assertTrue(backup.opened.isEmpty())
        assertEquals("exact", backup.loadedStreamable?.id)
    }

    @Test
    fun exactAlbumBeyondFirstEightWinsAndRemixIsRejected() = runTest {
        val wanted = track().copy(album = Album("source", "Soundtrack"))
        val audio = AlbumProvider().apply {
            searchFeed = listOf<Shelf>(Shelf.Lists.Items("albums", "Albums",
                List(10) { Album("other$it", "Other $it") } + Album("correct", "Soundtrack")
            )).toFeed()
            tracks = listOf(track("Evil Deeds (Remix)", id = "mix"), track(id = "original"))
        }
        val combine = combine(settings(true), "metadata" to Provider(), "audio" to audio)
        assertEquals("original", combine.loadTrack(wanted, false).servers.first().id)
        assertEquals(listOf("correct"), audio.opened)
        assertEquals(2, audio.searches)
    }

    @Test
    fun manualDiscoveryStopsNewQueriesAfterFourSeconds() = runTest {
        var clock = 0L
        val audio = Provider(listOf(track()))
        val backup = Provider().apply { beforeSearch = { clock += 2_100_000_000L } }
        val combine = object : CombineExtension() {
            override fun discoveryTimeNanos() = clock
        }
        combine.setSettings(settings(true).apply { putString("stream_extension_1", "backup") })
        combine.setMusicExtensions(listOf(extension("metadata", Provider()), extension("audio", audio), extension("backup", backup)))
        val selected = combine.loadTrack(track(), false).servers[1]
        try {
            combine.loadStreamableMedia(selected, false)
            fail("Expected exhausted discovery")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty().contains("could not find"))
        }
        assertEquals(2, backup.searches)
        assertEquals(0, backup.streamLoads)
    }

    private fun extension(id: String, provider: Provider): MusicExtension = MusicExtension(
        Metadata("", "", ImportType.File, ExtensionType.MUSIC, id, id, "1", "", ""),
        Injectable<ExtensionClient>({ provider }, emptyList())
    )

    private fun combine(settings: MockedSettings, vararg providers: Pair<String, Provider>) = CombineExtension().apply {
        setSettings(settings)
        setMusicExtensions(providers.map { (id, provider) -> extension(id, provider) })
    }

    private fun settings(firstAvailable: Boolean = false) = MockedSettings().apply {
        putString(CombineExtension.KEY_METADATA_EXT, "metadata")
        putString(CombineExtension.KEY_STREAM_EXT, "audio")
        putBoolean(CombineExtension.KEY_FIRST_AVAILABLE, firstAvailable)
    }

    @Test
    fun podcastPlaceholderPreservesEpisodeIdentityAndBypassesMusicInBothModes() = runTest {
        val wanted = Track("spotify:episode:test", "A conversation", type = Track.Type.Podcast,
            album = Album("spotify:show:show", "Example Show", type = Album.Type.Show), duration = 120000)
        for (priority in listOf(true, false)) {
            val meta = object : Provider() {
                override suspend fun loadTrack(track: Track, isDownload: Boolean): Track =
                    Track("spotify:track:0000000000000000000000", "")
            }
            val music = Provider()
            val client = object : CombineExtension() {
                override suspend fun resolvePodcast(track: Track): PodcastResolution? {
                    assertEquals(wanted.id, track.id)
                    assertEquals(wanted.title, track.title)
                    assertEquals(wanted.album, track.album)
                    return PodcastResolution("https://publisher.example/episode.mp3")
                }
                override suspend fun validatePodcastUrl(url: String) {
                    assertEquals("https://publisher.example/episode.mp3", url)
                }
            }.apply {
                setSettings(settings(priority))
                setMusicExtensions(listOf(extension("metadata", meta), extension("audio", music)))
            }
            val result = client.loadTrack(wanted, false)
            assertEquals(wanted.id, result.id)
            assertEquals("Podcast RSS", result.servers.single().title)
            val media = client.loadStreamableMedia(result.servers.single(), false) as Streamable.Media.Server
            assertEquals("https://publisher.example/episode.mp3", (media.sources.single() as Streamable.Source.Http).request.url)
            assertEquals(0, music.searches)
            assertEquals(0, music.trackLoads)
            assertEquals(0, music.streamLoads)
        }
    }

    @Test
    fun validNativePodcastDoesNotSearchMusicOrRssEvenWithNoAudioProvider() = runTest {
        val wanted = Track("spotify:episode:test", "Episode", type = Track.Type.Podcast)
        val meta = Provider()
        val music = Provider()
        val client = object : CombineExtension() {
            override suspend fun resolvePodcast(track: Track): PodcastResolution? = error("Unexpected RSS lookup")
        }.apply {
            setSettings(settings(true).apply { putString(CombineExtension.KEY_STREAM_EXT, "none") })
            setMusicExtensions(listOf(extension("metadata", meta), extension("audio", music)))
        }
        val loaded = client.loadTrack(wanted, false)
        client.loadStreamableMedia(loaded.servers.single(), false)
        assertEquals(1, meta.streamLoads)
        assertEquals(0, music.searches)
    }

    @Test
    fun spotifyPodcastSkipsMusicFeedButMusicFeedStillWorks() = runTest {
        val musicFeed = emptyList<Shelf>().toFeed()
        var calls = 0
        val spotify = object : Provider() {
            override suspend fun loadFeed(track: Track): Feed<Shelf>? {
                calls++
                check(!isPodcastTrack(track)) { "Spotify HTTP 400" }
                return musicFeed
            }
        }
        val client = combine(settings().apply {
            putString(CombineExtension.KEY_METADATA_EXT, "spotify")
        }, "spotify" to spotify, "audio" to Provider())
        val episodes = listOf(
            Track("spotify:episode:test", "Episode"),
            Track("episode2", "Episode", type = Track.Type.Podcast),
            track(id = "episode3").copy(album = Album("show", "Show", type = Album.Type.Show))
        )
        for (episode in episodes) assertNull(client.loadFeed(episode))
        assertEquals(0, calls)
        assertSame(musicFeed, client.loadFeed(track(id = "spotify:track:song")))
        assertEquals(1, calls)
    }

    @Test
    fun nonSpotifyPodcastFeedRemainsAvailable() = runTest {
        val feed = emptyList<Shelf>().toFeed()
        val meta = object : Provider() {
            override suspend fun loadFeed(track: Track): Feed<Shelf>? = feed
        }
        val client = combine(settings(), "metadata" to meta, "audio" to Provider())
        assertSame(feed, client.loadFeed(Track("episode", "Episode", type = Track.Type.Podcast)))
    }

    @Test
    fun disabledPodcastDoesNotInvokeMusicProviders() = runTest {
        val meta = Provider()
        val music = Provider()
        val client = combine(settings().apply { putBoolean(CombineExtension.KEY_PODCAST, false) },
            "metadata" to meta, "audio" to music)
        try {
            client.loadTrack(Track("spotify:episode:test", "Episode"), false)
            fail("Expected disabled podcast")
        } catch (_: IllegalStateException) {}
        assertEquals(0, meta.trackLoads)
        assertEquals(0, music.searches)
    }

    @Test
    fun classicSearchesConcurrentlyAndPreservesConfiguredOrder() = runTest {
        val audio = Provider(listOf(track(id = "preferred")))
        val backup = Provider(listOf(track(id = "backup")))
        val backupStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        audio.beforeSearch = { backupStarted.await() }
        backup.beforeSearch = { backupStarted.complete(Unit) }
        val config = settings(false).apply { putString("stream_extension_1", "backup") }
        val combine = combine(config, "metadata" to Provider(), "audio" to audio, "backup" to backup)
        val loaded = kotlinx.coroutines.withTimeout(1000L) { combine.loadTrack(track(), false) }
        assertEquals(listOf("preferred", "backup"), loaded.servers.map { it.id })
    }

    @Test
    fun classicTenProvidersRespectConcurrencyLimitAndOrder() = runTest {
        var active = 0
        var peak = 0
        val providers = (0..9).map { index ->
            val id = if (index == 0) "audio" else "backup$index"
            id to Provider(listOf(track(id = id))).apply {
                beforeSearch = {
                    active++
                    peak = maxOf(peak, active)
                    try { delay(100L) } finally { active-- }
                }
            }
        }
        val config = settings(false).apply {
            for (index in 1..9) putString("stream_extension_$index", "backup$index")
        }
        val combine = combine(config, "metadata" to Provider(), *providers.toTypedArray())
        val loaded = kotlinx.coroutines.withTimeout(2000L) { combine.loadTrack(track(), false) }
        assertEquals(providers.map { it.first }, loaded.servers.map { it.id })
        assertTrue(peak in 2..4)
        assertEquals(0, active)
    }

    @Test
    fun prioritySwitchPreservesExistingPreference() = runTest {
        for (initial in listOf(false, true)) {
            val config = settings(initial)
            val combine = combine(config, "metadata" to Provider(), "audio" to Provider())
            val mode = combine.getSettingItems()
                .filterIsInstance<dev.brahmkshatriya.echo.common.settings.SettingSwitch>()
                .single { it.key == CombineExtension.KEY_FIRST_AVAILABLE }
            assertFalse(mode.defaultValue)
            assertEquals(initial, config.getBoolean(CombineExtension.KEY_FIRST_AVAILABLE))
        }
    }

    @Test
    fun providerTimeoutAllowsSequentialBackupButParentTimeoutDoesNot() = runTest {
        val audio = Provider(listOf(track())).apply {
            beforeSearch = { kotlinx.coroutines.withTimeout(10L) { delay(100L) } }
        }
        val backup = Provider(listOf(track(id = "backup")))
        val config = settings(true).apply { putString("stream_extension_1", "backup") }
        val combine = combine(config, "metadata" to Provider(), "audio" to audio, "backup" to backup)
        assertEquals("backup", combine.loadTrack(track(), false).servers.first().id)
        assertEquals(1, backup.searches)
        audio.beforeSearch = { delay(100L) }
        try {
            kotlinx.coroutines.withTimeout(10L) { combine.loadTrack(track(), false) }
            fail("Expected parent timeout")
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {}
        assertEquals(1, backup.searches)
    }

    @Test
    fun searchCacheReloadsNativeTrackAndInvalidatesUnplayableMatch() = runTest {
        val audio = Provider(listOf(track(id = "old")))
        val combine = combine(settings(true), "metadata" to Provider(), "audio" to audio)
        assertEquals("old", combine.loadTrack(track(), false).servers.first().id)
        assertEquals("old", combine.loadTrack(track(), false).servers.first().id)
        assertEquals(1, audio.searches)
        assertEquals(2, audio.trackLoads)
        audio.unplayableIds = setOf("old")
        audio.results = listOf(track(id = "new"))
        assertEquals("new", combine.loadTrack(track(), false).servers.first().id)
        assertEquals(2, audio.searches)
    }

    @Test
    fun unresolvedSearchIsNotCached() = runTest {
        val audio = Provider()
        val combine = combine(settings(true), "metadata" to Provider(), "audio" to audio)
        assertTrue(combine.loadTrack(track(), false).servers.isEmpty())
        audio.results = listOf(track(id = "new"))
        assertEquals("new", combine.loadTrack(track(), false).servers.first().id)
    }

    @Test
    fun spotifyCooldownUsesPlaylistMetadataAndKeepsPriority() = runTest {
        val metadata = Provider().apply {
            loadFailure = java.io.IOException("Spotify authentication temporarily unavailable (cooldown)")
        }
        val audio = Provider(listOf(track(id = "audio-track")))
        val backup = Provider(listOf(track(id = "backup-track")))
        val config = settings(true).apply {
            putString(CombineExtension.KEY_METADATA_EXT, "spotify")
            putString("stream_extension_1", "backup")
        }
        val combine = combine(config, "spotify" to metadata, "audio" to audio, "backup" to backup)
        repeat(30) { index ->
            val wanted = track(id = "spotify:track:$index")
            val loaded = combine.loadTrack(wanted, false)
            assertEquals(wanted.id, loaded.id)
            assertEquals(listOf("audio", "backup"), loaded.servers.map { it.extras["stream_ext_id"] })
        }
        assertEquals(1, metadata.trackLoads)
        assertEquals(30, audio.searches)
        assertEquals(0, backup.searches)
    }

    @Test
    fun spotifyUnrelatedErrorsAndCancellationAreNotMasked() = runTest {
        val metadata = Provider()
        val audio = Provider(listOf(track()))
        val config = settings(true).apply { putString(CombineExtension.KEY_METADATA_EXT, "spotify") }
        val combine = combine(config, "spotify" to metadata, "audio" to audio)
        for (error in listOf(IllegalStateException("unrelated"), CancellationException("cancelled"))) {
            metadata.loadFailure = error
            try {
                combine.loadTrack(track(), false)
                fail("Expected original failure")
            } catch (actual: Exception) { assertSame(error, actual) }
        }
        assertEquals(0, audio.searches)
    }

    @Test
    fun streamSettingsIncludeMetadataAndExcludeDisabledProviders() = runTest {
        val config = settings()
        val combine = combine(config, "metadata" to Provider(), "audio" to Provider())
        combine.setMusicExtensions(listOf(
            extension("metadata", Provider()),
            extension("audio", Provider()),
            extension("disabled", Provider()).let { it.copy(metadata = it.metadata.copy(isEnabled = false)) },
            extension(CombineExtension.COMBINE_ID, Provider())
        ))
        val choices = combine.getSettingItems().filterIsInstance<dev.brahmkshatriya.echo.common.settings.SettingList>()
            .single { it.key == CombineExtension.KEY_STREAM_EXT }.entryValues
        assertEquals(listOf("none", "metadata", "audio"), choices)
        config.putString("stream_extension", "disabled")
        try {
            combine.loadTrack(track(), false)
            fail("Expected invalid provider configuration")
        } catch (error: IllegalStateException) {
            assertTrue(error.message.orEmpty().contains("no audio providers selected"))
        }
        combine.setMusicExtensions(emptyList())
        assertTrue(combine.getSettingItems().isNotEmpty())
    }

    @Test
    fun priorityDoesNotOverflowAndProviderReceivesUnmodifiedStreamAfterSerialization() = runTest {
        val original = Streamable.server("preferred", Int.MIN_VALUE, "Original", mapOf("stream_ext_id" to "provider-owned", "token" to "secret"))
        val audio = Provider(listOf(track())).apply { streams = listOf(original) }
        val backup = Provider(listOf(track())).apply { streams = listOf(Streamable.server("backup", Int.MAX_VALUE)) }
        val config = settings().apply { putString("stream_extension_1", "backup") }
        val combine = combine(config, "metadata" to Provider(), "audio" to audio, "backup" to backup)
        val result = combine.loadTrack(track(), false)
        assertEquals(listOf("preferred", "backup"), result.servers.sortedByDescending { it.quality }.map { it.id })
        val restored = Json.decodeFromString<Streamable>(Json.encodeToString(result.servers.first()))
        combine.loadStreamableMedia(restored, false)
        assertEquals(original, audio.loadedStreamable)
    }

    @Test
    fun firstAvailableDoesNotSearchUnusedBackupsAndAllModeStillHonorsPriority() = runTest {
        for (firstAvailable in listOf(false, true)) {
            val audio = Provider(listOf(track(id = "preferred"))).apply { beforeSearch = { delay(100) } }
            val backup = Provider(listOf(track(id = "backup")))
            val config = settings(firstAvailable).apply {
                putString("stream_extension_1", "audio") // Duplicate selections should not cause duplicate work.
                putString("stream_extension_2", "backup")
            }
            val combine = combine(config, "metadata" to Provider(), "audio" to audio, "backup" to backup)
            val result = combine.loadTrack(track(), false)
            assertEquals("preferred", result.servers.first().id)
            assertEquals(1, audio.searches)
            assertEquals(if (firstAvailable) 0 else 1, backup.searches)
        }
    }

    @Test
    fun priorityModeLoadsAlternativesOnlyWhenSelected() = runTest {
        val audio = Provider(listOf(track(id = "preferred")))
        val backup = Provider(listOf(track(id = "backup-track")))
        val third = Provider(listOf(track(id = "third-track")))
        val config = settings(true).apply {
            putString("stream_extension_1", "backup")
            putString("stream_extension_2", "third")
        }
        val combine = combine(config, "metadata" to Provider(), "audio" to audio, "backup" to backup, "third" to third)
        val loaded = combine.loadTrack(track(), false)
        assertEquals(listOf("audio", "backup", "third"), loaded.servers.map { it.extras["stream_ext_id"] })
        assertEquals(0, backup.searches)
        assertEquals(0, third.searches)
        val selected = Json.decodeFromString<Streamable>(Json.encodeToString(loaded.servers[1]))
        combine.loadStreamableMedia(selected, false)
        assertEquals(1, backup.searches)
        assertEquals("backup-track", backup.loadedStreamable?.id)
        assertEquals(0, third.searches)
        backup.mediaFailure = IllegalStateException("selected provider failed")
        try {
            combine.loadStreamableMedia(selected, false)
            fail("Expected manual provider failure")
        } catch (error: IllegalStateException) {
            assertSame(backup.mediaFailure, error)
        }
        assertEquals(0, third.searches)
        assertEquals(0, audio.streamLoads)
        combine.loadTrack(track(), false)
        assertEquals(1, audio.searches)
    }

    @Test
    fun priorityGroupsNativeServersIntoOneProviderAndPreservesSources() = runTest {
        val audio = Provider(listOf(track())).apply {
            streams = listOf(Streamable.server("high", 320), Streamable.server("low", 128))
        }
        val backup = Provider(listOf(track()))
        val config = settings(true).apply { putString("stream_extension_1", "backup") }
        val combine = combine(config, "metadata" to Provider(), "audio" to audio, "backup" to backup)
        val loaded = combine.loadTrack(track(), false)
        assertEquals(listOf("audio", "backup"), loaded.servers.map { it.title })
        val media = combine.loadStreamableMedia(loaded.servers.first(), false) as Streamable.Media.Server
        assertEquals(listOf("https://test/high", "https://test/low"), media.sources.map { (it as Streamable.Source.Http).request.url })
        assertFalse(media.merged)
        assertEquals(listOf(320, 128), media.sources.map { (it as Streamable.Source.Http).quality })
        assertEquals(0, backup.searches)
        audio.mediaFailure = IllegalStateException("failed")
        try {
            combine.loadStreamableMedia(loaded.servers.first(), false)
            fail("Expected provider failure")
        } catch (error: IllegalStateException) { assertSame(audio.mediaFailure, error) }
        assertEquals(0, backup.searches)
    }

    @Test
    fun priorityModeSearchesTenProvidersInOrderAndRestartsForEachTrack() = runTest {
        for (priorityMode in listOf(true, false)) {
            val order = mutableListOf<String>()
            val config = settings(priorityMode)
            val providers = (0..9).map { index ->
                val id = if (index == 0) "audio" else "backup$index"
                if (index > 0) config.putString("stream_extension_$index", id)
                id to Provider(listOf(track(id = id))).apply {
                    beforeSearch = { order.add(id); delay(10); order.add("done:$id") }
                }
            }
            val combine = combine(config, "metadata" to Provider(), *providers.toTypedArray())
            val expected = if (priorityMode) listOf("audio") else providers.map { it.first }
            repeat(2) {
                order.clear()
                val loaded = combine.loadTrack(track(id = "order-$it"), false)
                assertEquals(10, loaded.servers.size)
                assertEquals(expected, loaded.servers.filterNot { it.id.startsWith("combine-deferred:") }.map { it.id })
                if (priorityMode) {
                    assertEquals(expected.flatMap { listOf(it, "done:$it") }, order)
                } else {
                    assertEquals(expected.toSet(), order.filterNot { it.startsWith("done:") }.toSet())
                    assertEquals(expected.size * 2, order.size)
                    val active = mutableSetOf<String>()
                    var peak = 0
                    order.forEach { event ->
                        if (event.startsWith("done:")) assertTrue(active.remove(event.removePrefix("done:")))
                        else {
                            assertTrue(active.add(event))
                            peak = maxOf(peak, active.size)
                            assertTrue(active.size <= 4)
                        }
                    }
                    assertTrue(active.isEmpty())
                    assertEquals(4, peak)
                }
            }
            if (priorityMode) {
                providers.take(9).forEach { (_, provider) -> provider.results = emptyList() }
                order.clear()
                assertEquals("backup9", combine.loadTrack(track(), false).servers.first().id)
                assertEquals(providers.map { it.first }, order.filterNot { it.startsWith("done:") }.distinct())
            }
        }
    }

    @Test
    fun searchPagingAndTrackErrorsDoNotPreventOtherProvidersFromWorking() = runTest {
        for (phase in listOf("search", "page", "track")) {
            for (firstAvailable in listOf(false, true)) {
                val audio = Provider(listOf(track())).apply {
                    val failure = IllegalStateException("provider failed")
                    when (phase) {
                        "search" -> searchFailure = failure
                        "page" -> searchFeed = Feed(emptyList()) { throw failure }
                        "track" -> loadFailure = failure
                    }
                }
                val config = settings(firstAvailable).apply { putString("stream_extension_1", "backup") }
                val combine = combine(config, "metadata" to Provider(), "audio" to audio, "backup" to Provider(listOf(track(id = "backup"))))
                assertEquals("backup", combine.loadTrack(track(), false).servers.first().id)
            }
        }
    }

    @Test
    fun continuesToOtherCandidatesInTheSameShelfWhenFirstHasNoAudio() = runTest {
        val audio = Provider(listOf(track(id = "unplayable"), track(id = "playable"))).apply { unplayableIds = setOf("unplayable") }
        val combine = combine(settings(), "metadata" to Provider(), "audio" to audio)
        assertEquals("playable", combine.loadTrack(track(), false).servers.single().id)
        audio.unplayableIds = emptySet()
        audio.streams = listOf(Streamable.background("video", 1))
        assertTrue(combine.loadTrack(track(), false).streamables.isEmpty())
    }

    @Test
    fun cancellationIsNeverTreatedAsAProviderFailure() = runTest {
        for (phase in listOf("search", "page", "track", "media")) {
            val audio = Provider(listOf(track()))
            val config = settings(true).apply { putString("stream_extension_1", "backup") }
            val backup = Provider(listOf(track()))
            val combine = combine(config, "metadata" to Provider(), "audio" to audio, "backup" to backup)
            val stream = combine.loadTrack(track(), false).servers.first()
            val cancellation = CancellationException("cancelled")
            when (phase) {
                "search" -> audio.searchFailure = cancellation
                "page" -> audio.searchFeed = Feed(emptyList()) { throw cancellation }
                "track" -> audio.loadFailure = cancellation
                "media" -> audio.mediaFailure = cancellation
            }
            try {
                if (phase == "media") combine.loadStreamableMedia(stream, false) else combine.loadTrack(track(id = "cancel-$phase"), false)
                fail("Cancellation swallowed during $phase")
            } catch (error: CancellationException) {
                assertSame(cancellation, error)
            }
            assertEquals(0, backup.searches)
        }
    }

    @Test
    fun allProviderFailuresPreservePrimaryCauseAndExcludeMetadata() = runTest {
        val primaryFailure = IllegalStateException("HTTP 403")
        val metadata = Provider()
        val audio = Provider(listOf(track())).apply { mediaFailure = primaryFailure }
        val backup = Provider(listOf(track())).apply { mediaFailure = IllegalStateException("HTTP 429") }
        val config = settings(false).apply { putString("stream_extension_1", "backup") }
        val combine = combine(config, "metadata" to metadata, "audio" to audio, "backup" to backup)
        val stream = combine.loadTrack(track(), false).servers.first()
        try {
            combine.loadStreamableMedia(stream, false)
            fail("Expected selected provider failure")
        } catch (error: IllegalStateException) {
            assertSame(primaryFailure, error.cause)
            assertTrue(error.message.orEmpty().contains("no matching alternative resolved"))
        }
        assertEquals(1, audio.streamLoads)
        assertEquals(1, backup.streamLoads)
        assertEquals(0, metadata.streamLoads)
    }

    @Test
    fun changedMetadataSelectionKeepsValidAudioProvider() = runTest {
        val config = settings()
        val audio = Provider(listOf(track()))
        val combine = combine(config, "metadata" to Provider(), "audio" to audio)
        val stream = combine.loadTrack(track(), false).servers.first()
        config.putString("metadata_extension", "audio")
        combine.loadStreamableMedia(stream, false)
        assertEquals(1, audio.streamLoads)
    }

    @Test
    fun selectedProviderFallsBackAndPreservesNativePayload() = runTest {
        for (firstAvailable in listOf(false)) {
            val config = settings(firstAvailable).apply { putString("stream_extension_1", "backup") }
            val metadata = Provider()
            val audio = Provider(listOf(track())).apply { mediaFailure = IllegalStateException("HTTP 429") }
            val backup = Provider(listOf(track(id = "backup-track")))
            val combine = combine(config, "metadata" to metadata, "audio" to audio, "backup" to backup)
            val stream = combine.loadTrack(track(), true).servers.first()
            combine.loadStreamableMedia(stream, true)
            assertEquals(Streamable.server("Evil Deeds", 100, extras = mapOf("token" to "original")), audio.loadedStreamable)
            assertEquals(true, audio.download)
            assertEquals(1, backup.streamLoads)
            assertEquals("backup-track", backup.loadedStreamable?.id)
            assertEquals(true, backup.download)
            assertEquals(0, metadata.streamLoads)
        }
    }

    @Test
    fun mediaRejectsUntaggedMetadataAndUnconfiguredProviders() = runTest {
        val metadata = Provider()
        val audio = Provider(listOf(track()))
        val combine = combine(settings(), "metadata" to metadata, "audio" to audio, "other" to Provider())
        for (id in listOf(null, "metadata", "other", "missing")) {
            val stream = Streamable.server("bad", 0, extras = id?.let { mapOf("stream_ext_id" to it) }.orEmpty())
            try {
                combine.loadStreamableMedia(stream, false)
                fail("Accepted forbidden provider: $id")
            } catch (_: IllegalArgumentException) { }
        }
        assertEquals(0, metadata.streamLoads)
        assertEquals(0, audio.streamLoads)
    }

    @Test
    fun metadataCanBeSelectedAsAudioViaLegacyOrPrioritySettings() = runTest {
        for (legacy in listOf(false, true)) {
            for (firstAvailable in listOf(false, true)) {
                // Metadata track has no native streams, so the metadata provider is used via search.
                val metadata = Provider(listOf(track(id = "metadata-track"))).apply {
                    unplayableIds = setOf("Evil Deeds")
                }
                val audio = Provider(listOf(track(id = "audio-track")))
                val config = settings(firstAvailable).apply {
                    if (legacy) putStringSet("stream_extension", setOf("metadata", "audio"))
                    else {
                        putString("stream_extension", "metadata")
                        putString("stream_extension_1", "audio")
                    }
                }
                val combine = combine(config, "metadata" to metadata, "audio" to audio)
                val loaded = combine.loadTrack(track(), false)
                val ids = loaded.servers.map { it.extras["stream_ext_id"] }
                assertTrue("legacy=$legacy priority=$firstAvailable ids=$ids", ids.contains("metadata"))
                if (!firstAvailable) assertTrue("legacy=$legacy ids=$ids", ids.contains("audio"))
                val metadataServer = loaded.servers.first { it.extras["stream_ext_id"] == "metadata" }
                combine.loadStreamableMedia(metadataServer, false)
                assertEquals("metadata-track", metadata.loadedStreamable?.id)
            }
        }
    }

    @Test
    fun metadataSelectionAndUnavailableSelectionsDoNotBlockLaterBackups() = runTest {
        val config = settings().apply {
            putString("stream_extension_1", "metadata")
            putString("stream_extension_2", "missing")
            putString("stream_extension_3", "backup")
        }
        val combine = combine(config, "metadata" to Provider(listOf(track(id = "metadata-track"))),
            "audio" to Provider(), "backup" to Provider(listOf(track(id = "backup"))))
        val ids = combine.loadTrack(track(), false).servers.map { it.extras["stream_ext_id"] }
        assertEquals(setOf("metadata", "backup"), ids.toSet())
    }

    @Test
    fun absentOrInvalidConfigurationNeverChoosesAnArbitraryProvider() = runTest {
        for (value in listOf(null, "none", "missing")) {
            val config = settings().apply { putString("stream_extension", value) }
            val combine = combine(config, "metadata" to Provider(), "audio" to Provider(listOf(track())))
            try {
                combine.loadTrack(track(), false)
                fail("Expected invalid provider configuration: $value")
            } catch (error: IllegalStateException) {
                assertTrue(error.message.orEmpty().contains("no audio providers selected"))
            }
        }
    }

    @Test
    fun issue9RejectsRegularRecordingsForAcousticRequests() = runTest {
        for (firstAvailable in listOf(false, true)) {
            for (title in listOf("Only Love Can Save Me Now", "Death by Rock and Roll")) {
                val wanted = track("$title - Acoustic", "The Pretty Reckless")
                val audio = Provider(listOf(track(title, "The Pretty Reckless", "studio")))
                val combine = combine(settings(firstAvailable), "metadata" to Provider(), "audio" to audio)
                assertTrue("Studio recording matched acoustic request: $title", combine.loadTrack(wanted, false).streamables.isEmpty())
            }
        }
    }

    @Test
    fun issue9SelectsAcousticRecordingEvenWhenStudioAppearsFirst() = runTest {
        val examples = listOf(
            "Only Love Can Save Me Now" to "Only Love Can Save Me Now - Acoustic",
            "Death by Rock and Roll" to "Death by Rock and Roll – Acoustic,"
        )
        for (firstAvailable in listOf(false, true)) {
            for ((baseTitle, metadataTitle) in examples) {
                for (audioTitle in listOf("$baseTitle (Acoustic)", "$baseTitle – Acoustic", "$baseTitle - Acoustic (feat. Guest)")) {
                    val metadata = Provider()
                    val audio = Provider(listOf(
                        track(baseTitle, "The Pretty Reckless", "studio"),
                        track("$baseTitle (Live)", "The Pretty Reckless", "live"),
                        track(audioTitle, "The Pretty Reckless", "acoustic")
                    ))
                    val combine = combine(settings(firstAvailable), "metadata" to metadata, "audio" to audio)
                    val loaded = combine.loadTrack(track(metadataTitle, "The Pretty Reckless"), false)
                    assertEquals(metadataTitle, "acoustic", loaded.servers.single().id)
                    val media = combine.loadStreamableMedia(loaded.servers.single(), false) as Streamable.Media.Server
                    assertEquals("https://test/acoustic", (media.sources.single() as Streamable.Source.Http).request.url)
                    assertEquals(0, metadata.streamLoads)
                }
            }
        }
    }

    @Test
    fun issue9FallbackNeverSubstitutesStudioWhenAcousticResolutionFails() = runTest {
        for (firstAvailable in listOf(false, true)) {
            for (title in listOf("Only Love Can Save Me Now", "Death by Rock and Roll")) {
                val wanted = track("$title - Acoustic", "The Pretty Reckless")
                val failure = IllegalStateException("Acoustic stream failed")
                val audio = Provider(listOf(wanted)).apply { mediaFailure = failure }
                val backup = Provider(listOf(track(title, "The Pretty Reckless", "studio")))
                val config = settings(firstAvailable).apply { putString("stream_extension_1", "backup") }
                val combine = combine(config, "metadata" to Provider(), "audio" to audio, "backup" to backup)
                val loaded = combine.loadTrack(wanted, false)
                assertEquals(listOf(wanted.id), loaded.servers.filterNot { it.id.startsWith("combine-deferred:") }.map { it.id })
                try {
                    combine.loadStreamableMedia(loaded.servers.first(), false)
                    fail("Fallback substituted studio recording: $title")
                } catch (error: IllegalStateException) {
                    if (firstAvailable) assertSame(failure, error) else {
                        assertSame(failure, error.cause)
                        assertTrue(error.message.orEmpty().contains("no matching alternative resolved"))
                    }
                }
                assertEquals(0, backup.streamLoads)
            }
        }
    }

    @Test
    fun titleMatchingRejectsSubstringsAndDifferentVersionsOrArtists() = runTest {
        val examples = listOf(
            track("Evil Deeds") to listOf(track("Evil"), track("Evil Deeds", id = "correct")),
            track("Only Love Can Save Me Now - Acoustic") to listOf(
                track("Only Love Can Save Me Now"), track("Only Love Can Save Me Now – Acoustic,", id = "correct")
            ),
            track("Desires (ft. Future)", "Drake") to listOf(track("Desires", "Other Artist"), track("Desires", "Drake", "correct")),
            track("Song", "John Smith") to listOf(track("Song", "John Doe"), track("Song", "John Smith", "correct")),
            track("Song") to listOf(track("Song - Eminem.m4a", "Other Artist"), track("Song", id = "correct")),
            track("Song") to listOf(track("Song (Live)"), track("Song (Remix)"), track("Song", id = "correct")),
            track("Song (Part II)") to listOf(track("Song"), track("Song (Part II)", id = "correct")),
            track("Song feat. Guest - Acoustic") to listOf(track("Song"), track("Song - Acoustic", id = "correct")),
            track("Song ft. Guest (Live)") to listOf(track("Song"), track("Song (Live)", id = "correct")),
            track("Evil Deeds") to listOf(track("Evil - Eminem.m4a"), track("Evil Deeds - Eminem.m4a", id = "correct"))
        )
        for ((wanted, candidates) in examples) {
            val combine = combine(settings(), "metadata" to Provider(), "audio" to Provider(candidates))
            assertEquals(wanted.title, "correct", combine.loadTrack(wanted, false).servers.single().id)
        }
    }

    @Test
    fun combinedArtistCreditsMatchWithoutIsrcInBothModes() = runTest {
        val wanted = track("Become a Legend", "Instrumental Core", "spotify-example").copy(
            artists = listOf(Artist("ic", "Instrumental Core"), Artist("rsm", "Really Slow Motion")), duration = 220000L)
        for (priority in listOf(true, false)) {
            val wrong = track("Become a Legend", "Instrumental Core Tribute", "wrong")
            val correct = track("Become a Legend", "Instrumental Core & Really Slow Motion", "95058602").copy(duration = 220000L)
            val audio = Provider(listOf(wrong, correct))
            val extension = combine(settings(priority), "metadata" to Provider(), "audio" to audio)
            assertEquals("95058602", extension.loadTrack(wanted, false).servers.single().id)
        }
    }

    @Test
    fun matchingIsrcAllowsCreditDifferenceButNotDifferentVersion() = runTest {
        val wanted = track("Become a Legend", "Instrumental Core").copy(isrc = "TCACD1575073", duration = 220000L)
        val wrong = track("Become a Legend (Live)", "Other Credit", "wrong").copy(isrc = wanted.isrc)
        val correct = track("Become a Legend", "Other Credit", "correct").copy(isrc = wanted.isrc, duration = 220000L)
        val extension = combine(settings(false), "metadata" to Provider(), "audio" to Provider(listOf(wrong, correct)))
        assertEquals("correct", extension.loadTrack(wanted, false).servers.single().id)
    }

    @Test
    fun featuredArtistAndPunctuationDifferencesAreAccepted() = runTest {
        val wanted = track("Don't Stop (feat. Guest)", "Main Artist")
        val candidate = track("Don’t Stop", "MAIN ARTIST", "correct")
        val combine = combine(settings(), "metadata" to Provider(), "audio" to Provider(listOf(candidate)))
        assertEquals("correct", combine.loadTrack(wanted, false).servers.single().id)
    }

    @Test
    fun issue8MatchesDreamvilleWithCreditsWithoutLosingVersionsOrArtists() = runTest {
        // Public Spotify album 2n3quCZ0anEa46j2IveacI / Deezer album 102427652.
        val albumTitles = listOf(
            "Under The Sun (with J. Cole & Lute feat. DaBaby)" to "Under The Sun",
            "Down Bad (feat. JID, Bas, J. Cole, EARTHGANG & Young Nudy)" to "Down Bad",
            "LamboTruck (with Cozz feat. REASON & Childish Major)" to "LamboTruck",
            "Swivel (with EARTHGANG) - From The Album \"Mirrorland\"" to "Swivel (From The Album \"Mirrorland\")",
            "Oh Wow...Swerve (with J. Cole feat. Zoink Gang, KEY! & Maxo Kream)" to "Oh Wow...Swerve",
            "Don't Hit Me Right Now (with Bas & Cozz feat. Yung Baby Tate, Guapdad 4000 & Buddy)" to "Don't Hit Me Right Now",
            "Wells Fargo (with JID & EARTHGANG feat. Buddy & Guapdad 4000) - Interlude" to "Wells Fargo (Interlude)",
            "Sleep Deprived (with Lute & Omen feat. Mez & DaVionne)" to "Sleep Deprived",
            "Self Love (with Ari Lennox & Bas feat. Baby Rose)" to "Self Love",
            "Ladies, Ladies, Ladies (with JID feat. T.I.)" to "Ladies, Ladies, Ladies",
            "Costa Rica (with Bas & JID feat. Guapdad 4000, Reese LAFLARE, Jace, Mez, Smokepurpp, Buddy & Ski Mask The Slump God)" to "Costa Rica",
            "1993 (with J. Cole, JID, Cozz & EARTHGANG feat. Smino & Buddy)" to "1993",
            "Rembrandt...Run It Back (with JID & J. Cole feat. Vince Staples)" to "Rembrandt...Run It Back",
            "Sunset (with J. Cole feat. Young Nudy)" to "Sunset",
            "Got Me (with Ari Lennox & Omen feat. Ty Dolla \$ign & Dreezy)" to "Got Me",
            "MIDDLE CHILD" to "MIDDLE CHILD",
            "PTSD (with Omen feat. Mereba, Deante' Hitchcock & St. Beauty)" to "PTSD",
            "Sacrifices (with EARTHGANG & J. Cole feat. Smino & Saba)" to "Sacrifices"
        )
        val versionTitles = listOf(
            "Song (with Guest) - Acoustic" to "Song (Acoustic)",
            "Song (Live) (with Guest)" to "Song - Live",
            "Song [WITH Guest] (Remix)" to "Song - Remix",
            "Song (with Guest) - Interlude" to "Song (Interlude)",
            "With A Little Help From My Friends" to "With A Little Help From My Friends",
            "Love With You" to "Love With You"
        )
        val titles = albumTitles + versionTitles
        for (firstAvailable in listOf(false, true)) {
            for ((wantedTitle, audioTitle) in titles + titles.map { (a, b) -> b to a }) {
                val artist = if (wantedTitle == "MIDDLE CHILD") "J. Cole" else "Dreamville"
                val wanted = track(wantedTitle, artist)
                val audio = Provider(listOf(
                    track(audioTitle, "Other Artist", "wrong-artist"),
                    track("Song", artist, "studio"),
                    track("Song (Instrumental)", artist, "different-version"),
                    track(audioTitle, artist, "correct")
                ))
                val metadata = Provider()
                val combine = combine(settings(firstAvailable), "metadata" to metadata, "audio" to audio)
                val loaded = combine.loadTrack(wanted, false)
                assertEquals(wantedTitle, "correct", loaded.servers.singleOrNull()?.id)
                assertFalse("Unclean search: ${audio.lastQuery}", audio.lastQuery!!.contains("(with ", true))
                assertFalse("Unclean search: ${audio.lastQuery}", audio.lastQuery!!.contains("[with ", true))
                val media = combine.loadStreamableMedia(loaded.servers.single(), false) as Streamable.Media.Server
                assertEquals("https://test/correct", (media.sources.single() as Streamable.Source.Http).request.url)
                assertEquals(0, metadata.streamLoads)
            }
        }
    }

    @Test
    fun crossLanguageAliasIsSharedWithOtherProviderWithoutIsrc() = runTest {
        // Test case only: no title or ID is hardcoded in the matcher.
        val wanted = track("カーテンコール", "Yuuri", "spotify:track:3vwgJifwUJHSy7BsvY6puE")
            .copy(isrc = "JPABC2400001", duration = 243100L)
        for (priority in listOf(true, false)) {
            val primary = Provider().apply {
                beforeSearch = {
                    results = if (lastQuery == "カーテンコール Yuuri")
                        listOf(wanted.copy(id = "deezer", title = "Curtain Call")) else emptyList()
                }
            }
            val youtubeQueries = mutableListOf<String>()
            val youtube = Provider().apply {
                beforeSearch = {
                    youtubeQueries.add(lastQuery.orEmpty())
                    if (!priority && searches == 1) delay(100L)
                    results = if (lastQuery == "Curtain Call Yuuri")
                        listOf(wanted.copy(id = "ytm", title = "Curtain Call (カーテンコール)", isrc = null))
                    else emptyList()
                }
            }
            val config = settings(priority).apply { putString("stream_extension_1", "Youtube_music") }
            val client = combine(config, "metadata" to Provider(), "audio" to primary, "Youtube_music" to youtube)
            val loaded = client.loadTrack(wanted, false)
            assertEquals("deezer", loaded.servers.first().id)
            client.loadStreamableMedia(loaded.servers[1], false)
            assertEquals("ytm", youtube.loadedStreamable?.id)
            assertTrue("priority=$priority queries=$youtubeQueries", youtubeQueries.contains("Curtain Call Yuuri"))
        }
    }

    @Test
    fun crossLanguageAliasRequiresCompatibleArtistWithoutIsrc() = runTest {
        val wanted = track("カーテンコール", "HongMaoBAND").copy(isrc = "JPABC2400001", duration = 243100L)
        val primary = Provider(listOf(wanted.copy(id = "deezer", title = "Curtain Call",
            artists = listOf(Artist("x", "红猫BAND")))))
        val wrong = Provider(listOf(wanted.copy(id = "wrong", title = "Curtain Call",
            artists = listOf(Artist("x", "Other Artist")), isrc = null))).apply {
            beforeSearch = { results = if (lastQuery == "Curtain Call HongMaoBAND") listOf(
                wanted.copy(id = "wrong", title = "Curtain Call", artists = listOf(Artist("x", "Other Artist")), isrc = null)
            ) else emptyList() }
        }
        val config = settings(false).apply { putString("stream_extension_1", "Youtube_music") }
        val first = combine(config, "metadata" to Provider(), "audio" to primary, "Youtube_music" to wrong)
        assertEquals(listOf("deezer"), first.loadTrack(wanted, false).servers.map { it.id })

        val right = Provider().apply {
            beforeSearch = {
                if (searches == 1) delay(50L)
                results = if (lastQuery == "Curtain Call HongMaoBAND" || lastQuery == "カーテンコール HongMaoBAND")
                    listOf(wanted.copy(id = "ytm", title = "Curtain Call",
                        artists = listOf(Artist("x", "红猫BAND")), isrc = null))
                else emptyList()
            }
        }
        val second = combine(config, "metadata" to Provider(), "audio" to primary, "Youtube_music" to right)
        val loaded = second.loadTrack(wanted, false)
        assertEquals("ytm", loaded.servers[1].id)
    }

    @Test
    fun sameTitleNativeArtistCreditMatchesOnlyWithTightDurationAndNoIsrc() = runTest {
        // Test case only: no title or artist name is hardcoded in the matcher.
        val wanted = track("夜空", "Hoshi", "spotify-example").copy(isrc = "JPABC2400002", duration = 240500L)
        fun candidate(id: String, artist: String = "星", title: String = "夜空",
                      isrc: String? = null, duration: Long? = 240000L) =
            track(title, artist, id).copy(isrc = isrc, duration = duration)
        val wrongArtist = candidate("wrong-artist", artist = "Other Singer")
        val wrongDuration = candidate("wrong-duration", duration = 250000L)
        val wrongIsrc = candidate("wrong-isrc", isrc = "JPABC2409999")
        val wrongVersion = candidate("wrong-version", title = "夜空 (Live)")
        val correct = candidate("correct")
        for (priority in listOf(true, false)) {
            val audio = Provider(listOf(wrongArtist, wrongDuration, wrongIsrc, wrongVersion, correct))
            val combine = combine(settings(priority), "metadata" to Provider(), "audio" to audio)
            assertEquals("correct", combine.loadTrack(wanted, false).servers.single().id)
        }
        val withoutIsrc = combine(settings(false), "metadata" to Provider(),
            "audio" to Provider(listOf(correct)))
        assertTrue(withoutIsrc.loadTrack(wanted.copy(isrc = null), false).streamables.isEmpty())
    }

    @Test
    fun albumTrackWithoutArtistUsesAlbumArtistForMatching() = runTest {
        val wanted = track("夜空", "Hoshi", "spotify-example").copy(isrc = "JPABC2400002", duration = 240500L,
            album = Album("source", "夜空"))
        val albumArtist = listOf(Artist("a", "星"))
        val audio = AlbumProvider().apply {
            searchFeed = listOf<Shelf>(Shelf.Lists.Items("albums", "Albums",
                listOf(Album("correct", "夜空", artists = albumArtist)))).toFeed()
            tracks = listOf(track("夜空", "", "album-track").copy(artists = emptyList(), duration = 242000L))
        }
        val combine = combine(settings(true), "metadata" to Provider(), "audio" to audio)
        assertEquals("album-track", combine.loadTrack(wanted, false).servers.first().id)
        assertEquals(listOf("correct"), audio.opened)
    }

    @Test
    fun aliasTitleMatchesUnknownArtistCreditWithoutIsrc() = runTest {
        // Test case only: no title or artist name is hardcoded in the matcher.
        val wanted = track("カーテンコール", "Yuuri", "spotify-example").copy(isrc = "JPABC2400003", duration = 243100L)
        fun youtube(title: String, artist: String, duration: Long? = 243000L) = Provider().apply {
            beforeSearch = {
                results = if (lastQuery == "Curtain Call Yuuri")
                    listOf(Track("ytm", title, artists = if (artist.isEmpty()) emptyList()
                        else listOf(Artist("x", artist)), duration = duration))
                else emptyList()
            }
        }
        val config = settings(true).apply { putString("stream_extension_1", "Youtube_music") }
        for (title in listOf("Curtain Call", "カーテンコール - Curtain Call")) {
            for (artist in listOf("Unknown", "")) {
                val primary = Provider(listOf(wanted.copy(id = "deezer", title = "Curtain Call")))
                val ytm = youtube(title, artist)
                val client = combine(config, "metadata" to Provider(), "audio" to primary, "Youtube_music" to ytm)
                val loaded = client.loadTrack(wanted, false)
                assertEquals("deezer", loaded.servers.first().id)
                client.loadStreamableMedia(loaded.servers[1], false)
                assertEquals("$title/$artist", "ytm", ytm.loadedStreamable?.id)
            }
        }
        val rejected = listOf(
            youtube("Curtain Call", "Other Artist"),
            youtube("Curtain Call", "Unknown", duration = 260000L),
            youtube("Curtain Call (Live)", "Unknown")
        )
        for (ytm in rejected) {
            val primary = Provider(listOf(wanted.copy(id = "deezer", title = "Curtain Call")))
            val client = combine(config, "metadata" to Provider(), "audio" to primary, "Youtube_music" to ytm)
            val loaded = client.loadTrack(wanted, false)
            try {
                client.loadStreamableMedia(loaded.servers[1], false)
                fail("Expected rejected candidate")
            } catch (_: IllegalArgumentException) { }
            assertNull(ytm.loadedStreamable)
        }
        val noAlias = youtube("Curtain Call", "Unknown")
        val alone = combine(config, "metadata" to Provider(), "audio" to noAlias)
        assertTrue(alone.loadTrack(wanted, false).streamables.isEmpty())
    }

    @Test
    fun diagnosticsClassifyDeferredDiscoveryMissAndSkipDuplicateCandidates() = runTest {
        val config = settings(true).apply {
            putBoolean(CombineExtension.KEY_DIAGNOSTICS, true)
            putString("stream_extension_1", "Youtube_music")
        }
        val wanted = track().copy(album = Album("source", "Soundtrack"))
        val audio = Provider(listOf(track(id = "preferred")))
        val other = Provider().apply {
            beforeSearch = {
                results = List(2) { track("Other", "Eminem", "dup") }
                searchFeed = listOf<Shelf>(Shelf.Lists.Tracks("tracks", "Tracks", List(2) { track("Other", "Eminem", "dup") })).toFeed()
            }
        }
        val client = combine(config, "metadata" to Provider(), "audio" to audio, "Youtube_music" to other)
        val selected = client.loadTrack(wanted, false).servers[1]
        try {
            client.loadStreamableMedia(selected, false)
            fail("Expected deferred discovery miss")
        } catch (_: IllegalArgumentException) { }
        client.getSettingItems()
        val report = config.getString("combine_diagnostic_report").orEmpty()
        assertTrue(report, report.contains("Combine Diagnostic Report v1.0.10-dev.3"))
        assertTrue(report, report.contains("errors classified discovery not found"))
        assertTrue(report, report.contains("deferred search misses"))
        assertTrue(report, report.contains("search duplicate candidates skipped"))
    }

    @Test
    fun metadataProviderReusesNativeStreamsWithoutSearch() = runTest {
        for (priority in listOf(false, true)) {
            val metadata = Provider()
            val config = settings(priority).apply {
                putString(CombineExtension.KEY_METADATA_EXT, "soundcloud")
                putString(CombineExtension.KEY_STREAM_EXT, "soundcloud")
            }
            val combine = combine(config, "soundcloud" to metadata)
            val loaded = combine.loadTrack(track(), false)
            assertEquals(0, metadata.searches)
            val server = loaded.servers.single()
            assertEquals("Evil Deeds", server.id)
            assertTrue(server.extras.containsKey("stream_ext_id"))
            combine.loadStreamableMedia(server, false)
            assertEquals("Evil Deeds", metadata.loadedStreamable?.id)
            assertEquals("original", metadata.loadedStreamable?.extras?.get("token"))
        }
    }

    @Test
    fun metadataProviderWithoutNativeStreamsStillSearches() = runTest {
        for (priority in listOf(false, true)) {
            val metadata = Provider().apply { unplayableIds = setOf("Evil Deeds") }
            val config = settings(priority).apply {
                putString(CombineExtension.KEY_METADATA_EXT, "soundcloud")
                putString(CombineExtension.KEY_STREAM_EXT, "soundcloud")
            }
            val combine = combine(config, "soundcloud" to metadata)
            assertTrue(combine.loadTrack(track(), false).streamables.isEmpty())
            assertTrue(metadata.searches > 0)
        }
    }

    @Test
    fun metadataStreamsAreNeverReturnedEvenWhenAudioFails() = runTest {
        for (firstAvailable in listOf(false, true)) {
            val metadata = Provider()
            val audio = Provider()
            val combine = combine(settings(firstAvailable), "metadata" to metadata, "audio" to audio)
            val result = combine.loadTrack(track(), false)
            assertTrue(result.streamables.isEmpty())
            assertEquals(0, metadata.streamLoads)
        }
    }
}
