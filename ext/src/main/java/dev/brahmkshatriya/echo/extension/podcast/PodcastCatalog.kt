/* Adapted from kekkox88/echo-nalivy-podcast (MIT). See THIRD_PARTY_NOTICES.md. */
package dev.brahmkshatriya.echo.extension.podcast

import dev.brahmkshatriya.echo.common.clients.ExtensionClient
import dev.brahmkshatriya.echo.common.clients.FollowClient
import dev.brahmkshatriya.echo.common.clients.HomeFeedClient
import dev.brahmkshatriya.echo.common.clients.LibraryFeedClient
import dev.brahmkshatriya.echo.common.clients.PlaylistClient
import dev.brahmkshatriya.echo.common.clients.SearchFeedClient
import dev.brahmkshatriya.echo.common.clients.TrackClient
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeedData
import dev.brahmkshatriya.echo.common.models.ImageHolder.Companion.toImageHolder
import dev.brahmkshatriya.echo.common.models.NetworkRequest.Companion.toGetRequest
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.common.models.Streamable.Media.Companion.toMedia
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.models.Track.Companion.toDurationString
import dev.brahmkshatriya.echo.common.settings.Setting
import dev.brahmkshatriya.echo.common.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import java.util.Locale
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Combine Podcast: RSS / Atom podcasts in Echo.
 * A show is an Echo Playlist, an episode is an Echo Track whose audio is the direct enclosure URL.
 * Show search uses the iTunes Search directory; audio always comes from the publisher's feed.
 * Internal Combine module; not registered as an additional extension.
 */
internal class PodcastCatalog : ExtensionClient, SearchFeedClient, HomeFeedClient, LibraryFeedClient,
    PlaylistClient, TrackClient, FollowClient {

    companion object {
        const val SHOW_PREFIX = "combine-podcast:show:"
        const val EPISODE_PREFIX = "combine-podcast:ep:"
        const val FAVORITES_ID = "combine-podcast:favorites"
        const val STREAM_PREFIX = "combine-podcast:rss:"
        const val PROVIDER_ID = "podcast_rss"
        fun isShow(item: EchoMediaItem) = item is Playlist && item.id.startsWith(SHOW_PREFIX)
        fun isPlaylist(item: Playlist) = isShow(item) || item.id == FAVORITES_ID
        fun isEpisode(track: Track) = track.id.startsWith(EPISODE_PREFIX)
        fun isArtist(artist: Artist) = artist.id.startsWith(SHOW_PREFIX) || artist.id.startsWith("combine-podcast:author:")
        fun isItem(item: EchoMediaItem) = when (item) {
            is Playlist -> isPlaylist(item)
            is Track -> isEpisode(item)
            is Artist -> isArtist(item)
            else -> false
        }
        fun isStream(stream: Streamable) = stream.id.startsWith(STREAM_PREFIX) && stream.extras["stream_ext_id"] == PROVIDER_ID
    }

    private fun label(it: String, en: String) = if (Locale.getDefault().language == "it") it else en

    private inline fun <T> safely(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) { null }

    private var settings: Settings? = null
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val shows = LinkedHashMap<String, Show>()
    private val storageLock = Any()

    override fun setSettings(settings: Settings) {
        this.settings = settings
    }

    override suspend fun getSettingItems(): List<Setting> = emptyList()

    // ── Followed shows (stored in the extension settings) ─────────────────────────

    private fun followedShows(): List<Show> {
        val raw = runCatching { settings?.getString("combine_podcast_followed") }.getOrNull().orEmpty()
        if (raw.isBlank()) return emptyList()
        val array = runCatching { json.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val feed = obj["feed"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (!RssFeed.safeHttps(feed)) return@mapNotNull null
            Show(
                feedUrl = feed,
                title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "Podcast" },
                author = obj["author"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                artwork = obj["art"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                description = obj["desc"]?.jsonPrimitive?.contentOrNull.orEmpty()
            )
        }
    }

    private fun saveFollowed(list: List<Show>) {
        val array = buildJsonArray {
            for (show in list.distinctBy { it.feedUrl }) {
                add(buildJsonObject {
                    put("feed", show.feedUrl)
                    put("title", show.title)
                    put("author", show.author)
                    put("art", show.artwork)
                    put("desc", show.description.take(1000))
                })
            }
        }
        runCatching { settings?.putString("combine_podcast_followed", array.toString()) }
    }

    // ── Mapping ────────────────────────────────────────────────────────────────────

    private fun showPlaylist(show: Show): Playlist {
        synchronized(shows) {
            if (shows.size >= 256) shows.remove(shows.keys.first())
            shows[RssFeed.showId(show.feedUrl)] = show
        }
        return Playlist(
            id = RssFeed.showId(show.feedUrl),
            title = show.title,
            isEditable = false,
            isPrivate = false,
            isRadioSupported = false,
            isFollowable = true,
            isSaveable = true,
            isLikeable = false,
            isHideable = false,
            isShareable = false,
            cover = show.artwork.takeIf { RssFeed.safeHttps(it) }?.toImageHolder(crop = true),
            authors = listOf(Artist(id = "combine-podcast:author:" + RssFeed.sha1(show.author.lowercase()), name = show.author.ifBlank { "Podcast" }, isFollowable = false, isSaveable = false, isLikeable = false)),
            description = show.description.take(2000),
            extras = mapOf(
                "feed" to show.feedUrl,
                "showTitle" to show.title,
                "showAuthor" to show.author,
                "showArt" to show.artwork,
                "showDesc" to show.description.take(1000)
            )
        )
    }

    private fun showOf(playlist: Playlist): Show {
        synchronized(shows) { shows[playlist.id] }?.let { return it }
        RssFeed.showFromPlaylistId(playlist.id, playlist.extras)?.let {
            synchronized(shows) { shows[playlist.id] = it }
            return it
        }
        throw IllegalStateException("Combine Podcast: show feed not found. Search the show again.")
    }

    private fun streamableOf(episode: Episode): Streamable = Streamable.server(
        id = STREAM_PREFIX + RssFeed.sha1(episode.enclosure),
        quality = 30,
        title = "RSS",
        extras = mapOf("url" to episode.enclosure, "mime" to episode.mime, "stream_ext_id" to PROVIDER_ID)
    )

    private fun episodeTrack(show: Show, episode: Episode): Track = Track(
        id = episode.id,
        title = episode.title,
        type = Track.Type.Podcast,
        isRadioSupported = false,
        isFollowable = false,
        isSaveable = true,
        isLikeable = true,
        isHideable = false,
        isShareable = false,
        artists = listOf(Artist(id = RssFeed.showId(show.feedUrl), name = show.title, isFollowable = false, isSaveable = false, isLikeable = false)),
        cover = episode.artwork.takeIf { RssFeed.safeHttps(it) }?.toImageHolder(crop = true),
        description = episode.description.take(1500).takeIf { it.isNotBlank() },
        duration = episode.durationMs.takeIf { it > 0 },
        extras = mapOf(
            "feed" to show.feedUrl,
            "show" to show.title,
            "enc" to episode.enclosure,
            "mime" to episode.mime,
            "desc" to episode.description.take(1500),
            "published" to episode.published.take(64)
        ),
        streamables = listOf(streamableOf(episode))
    )

    private fun favorites(): List<Track> = synchronized(storageLock) {
        safely { json.decodeFromString<List<Track>>(settings?.getString("combine_podcast_favorites").orEmpty()) }
            .orEmpty().filter { isEpisode(it) }
    }

    fun isFavorite(track: Track): Boolean = favorites().any { it.id == track.id }

    fun saveEpisode(track: Track, save: Boolean) = synchronized(storageLock) {
        require(isEpisode(track)) { "Not a Combine podcast episode" }
        val list = favorites().filterNot { it.id == track.id }
        val updated = if (save) listOf(track.copy(streamables = emptyList())) + list else list
        settings?.putString("combine_podcast_favorites", json.encodeToString(updated))
        Unit
    }

    private fun favoritePlaylist(): Playlist {
        val saved = favorites()
        return Playlist(
            id = FAVORITES_ID,
            title = label("Episodi salvati", "Saved podcast episodes"),
            isEditable = false,
            isPrivate = true,
            cover = saved.firstOrNull()?.cover,
            trackCount = saved.size.toLong(),
            isRadioSupported = false,
            isFollowable = false,
            isLikeable = false,
            isSaveable = false,
            isHideable = false,
            isShareable = false
        )
    }

    private fun showShelf(id: String, title: String, list: List<Show>): Shelf =
        Shelf.Lists.Items(
            id = id,
            title = title,
            list = list.map { showPlaylist(it) },
            type = Shelf.Lists.Type.Linear
        )

    // ── SearchFeedClient ───────────────────────────────────────────────────────────

    suspend fun searchShelves(query: String): List<Shelf> = withContext(Dispatchers.IO) {
        val text = query.trim()
        if (text.isEmpty()) return@withContext emptyList()
        if (text.startsWith("http://") || text.startsWith("https://")) {
            if (!RssFeed.safeHttps(text)) return@withContext emptyList()
            val (show, _) = safely { RssFeed.load(text) } ?: return@withContext emptyList()
            return@withContext listOf<Shelf>(showShelf("combine_podcast_url", "Podcast", listOf(show)))
        }
        val found = safely { RssFeed.searchDirectory(text, country = countryCode()) }.orEmpty()
        if (found.isEmpty()) emptyList()
        else listOf(showShelf("combine_podcast_shows", "Podcast", found))
    }

    override suspend fun loadSearchFeed(query: String): Feed<Shelf> =
        Feed(emptyList()) { searchShelves(query).toFeedData() }

    // ── Home / Library ─────────────────────────────────────────────────────────────

    private fun countryCode(): String {
        val raw = runCatching { settings?.getString("combine_podcast_country") }.getOrNull().orEmpty().trim().lowercase()
        if (raw.matches(Regex("[a-z]{2}"))) return raw
        val fromLocale = java.util.Locale.getDefault().country.orEmpty().lowercase()
        return if (fromLocale.matches(Regex("[a-z]{2}"))) fromLocale else "us"
    }

    suspend fun homeShelves(): List<Shelf> = withContext(Dispatchers.IO) {
        val followed = synchronized(storageLock) { followedShows() }
        val shelves = ArrayList<Shelf>()
        if (followed.isNotEmpty())
            shelves.add(showShelf("combine_podcast_followed", label("I tuoi podcast", "Your podcasts"), followed))
        // Same directory/chart workflow as Nalivy. Never part of audio provider discovery.
        val popular = if (followed.size >= 6) emptyList()
            else safely { RssFeed.topShows(countryCode()) }.orEmpty()
        if (popular.isNotEmpty())
            shelves.add(showShelf("combine_podcast_popular", label("Podcast popolari", "Popular podcasts"), popular))
        shelves
    }

    /**
     * Dedicated Podcast Home only: vertical, playable episode rows let Neptune's native
     * Home spotlight select the first episode with artwork. Keep show discovery below.
     * The mixed/Home All page still uses homeShelves() and never downloads these feeds.
     */
    suspend fun episodeHomeShelves(): List<Shelf> = withContext(Dispatchers.IO) {
        val followed = synchronized(storageLock) { followedShows() }
        val popular = if (followed.size >= 8) emptyList()
            else safely { RssFeed.topShows(countryCode()) }.orEmpty()
        buildEpisodeHome(followed, popular) { url ->
            runInterruptible(Dispatchers.IO) { RssFeed.load(url, timeoutMs = 4000) }
        }
    }

    internal suspend fun buildEpisodeHome(
        followed: List<Show>,
        popular: List<Show>,
        load: suspend (String) -> Pair<Show, List<Episode>>
    ): List<Shelf> = coroutineScope {
        val semaphore = Semaphore(4)
        val selected = (followed + popular).distinctBy { it.feedUrl }.take(8)
        val tracks = selected.map { directory ->
            async {
                semaphore.withPermit {
                    val (loaded, episodes) = safely { load(directory.feedUrl) }
                        ?: return@withPermit null
                    // Preserve the publisher's episode order; expose just its first playable entry.
                    val episode = episodes.firstOrNull() ?: return@withPermit null
                    val show = loaded.copy(artwork = loaded.artwork.takeIf(RssFeed::safeHttps)
                        ?: directory.artwork)
                    val art = episode.artwork.takeIf(RssFeed::safeHttps) ?: show.artwork
                    episodeTrack(show, episode.copy(artwork = art)).let { track ->
                        track.copy(subtitle = track.duration?.toDurationString())
                    }
                }
            }
        }.awaitAll().filterNotNull().distinctBy { it.id }

        buildList<Shelf> {
            // One Shelf.Item per episode, not a horizontal carousel or a numbered grid.
            addAll(tracks.map { Shelf.Item(it) })
            if (followed.isNotEmpty())
                add(showShelf("combine_podcast_followed", label("I tuoi podcast", "Your podcasts"), followed))
            if (popular.isNotEmpty())
                add(showShelf("combine_podcast_popular", label("Podcast popolari", "Popular podcasts"), popular))
        }
    }

    fun libraryShelves(): List<Shelf> {
        val followed = followedShows()
        val result = mutableListOf<Shelf>()
        if (followed.isNotEmpty())
            result.add(showShelf("combine_podcast_followed", label("I tuoi podcast", "Your podcasts"), followed))
        if (favorites().isNotEmpty()) result.add(Shelf.Lists.Items(
            id = "combine_podcast_favorites",
            title = label("Episodi salvati", "Saved podcast episodes"),
            list = listOf(favoritePlaylist()),
            type = Shelf.Lists.Type.Linear
        ))
        return result
    }

    override suspend fun loadHomeFeed(): Feed<Shelf> = Feed(emptyList()) { homeShelves().toFeedData() }
    override suspend fun loadLibraryFeed(): Feed<Shelf> = Feed(emptyList()) { libraryShelves().toFeedData() }

    // ── PlaylistClient: a show is a playlist ────────────────────────────────────────

    override suspend fun loadPlaylist(playlist: Playlist): Playlist = withContext(Dispatchers.IO) {
        if (playlist.id == FAVORITES_ID) return@withContext favoritePlaylist()
        val show = showOf(playlist)
        val (loaded, _) = safely { RssFeed.load(show.feedUrl) } ?: return@withContext playlist
        val merged = loaded.copy(
            title = loaded.title.ifBlank { show.title },
            author = loaded.author.ifBlank { show.author },
            artwork = loaded.artwork.ifBlank { show.artwork },
            description = loaded.description.ifBlank { show.description }
        )
        showPlaylist(merged)
    }

    override suspend fun loadTracks(playlist: Playlist): Feed<Track> = withContext(Dispatchers.IO) {
        if (playlist.id == FAVORITES_ID) return@withContext favorites().toFeed()
        val show = showOf(playlist)
        val (loaded, episodes) = RssFeed.load(show.feedUrl)
        val tracks = episodes.map { episodeTrack(loaded, it) }
        Feed(emptyList()) {
            val data = tracks.toFeedData()
            data
        }
    }

    override suspend fun loadFeed(playlist: Playlist): Feed<Shelf>? = null

    // ── TrackClient: an episode is a track with the direct enclosure URL ────────────

    override suspend fun loadTrack(track: Track, isDownload: Boolean): Track {
        require(isEpisode(track)) { "Not a Combine podcast episode" }
        val url = track.extras["enc"]?.takeIf(RssFeed::safeHttps)
            ?: throw IllegalStateException("Combine: podcast audio URL is missing. Reload the show.")
        val streamable = Streamable.server(
            id = STREAM_PREFIX + RssFeed.sha1(url),
            quality = 30,
            title = "RSS",
            extras = mapOf("url" to url, "mime" to track.extras["mime"].orEmpty(), "stream_ext_id" to PROVIDER_ID)
        )
        return track.copy(streamables = listOf(streamable))
    }

    override suspend fun loadStreamableMedia(streamable: Streamable, isDownload: Boolean): Streamable.Media = withContext(Dispatchers.IO) {
        require(isStream(streamable))
        val url = streamable.extras["url"].orEmpty()
        require(streamable.id == STREAM_PREFIX + RssFeed.sha1(url)) { "Invalid podcast enclosure" }
        RssFeed.requirePublicUrl(url)
        val source = Streamable.Source.Http(
            request = url.toGetRequest(),
            type = Streamable.SourceType.Progressive,
            quality = 30,
            title = "RSS"
        )
        source.toMedia()
    }

    override suspend fun loadFeed(track: Track): Feed<Shelf>? = withContext(Dispatchers.IO) {
        val feed = track.extras["feed"]?.takeIf(RssFeed::safeHttps) ?: return@withContext null
        val (show, episodes) = safely { RssFeed.load(feed) } ?: return@withContext null
        val other = episodes.filterNot { it.id == track.id }.take(30).map { episodeTrack(show, it) }
        val shelves = mutableListOf<Shelf>(showShelf("combine_podcast_show", "Podcast", listOf(show)))
        if (other.isNotEmpty()) shelves.add(Shelf.Lists.Tracks(
            id = "combine_podcast_episodes",
            title = label("Altri episodi", "More episodes"),
            list = other
        ))
        shelves.toFeed()
    }

    // ── FollowClient: follow a show without an account ──────────────────────────────

    override suspend fun isFollowing(item: EchoMediaItem): Boolean =
        isShow(item) && synchronized(storageLock) { followedShows().any { RssFeed.showId(it.feedUrl) == item.id } }

    override suspend fun followItem(item: EchoMediaItem, shouldFollow: Boolean) {
        if (item !is Playlist || !isShow(item)) return
        synchronized(storageLock) {
        val current = followedShows().filterNot { RssFeed.showId(it.feedUrl) == item.id }.toMutableList()
        if (shouldFollow) {
            val show = synchronized(shows) { shows[item.id] } ?: RssFeed.showFromPlaylistId(item.id, item.extras) ?: Show(
                feedUrl = item.extras["feed"].orEmpty(),
                title = item.title,
                author = item.authors.firstOrNull()?.name.orEmpty(),
                artwork = "",
                description = ""
            )
            if (RssFeed.safeHttps(show.feedUrl) && RssFeed.showId(show.feedUrl) == item.id) current.add(0, show)
        }
        saveFollowed(current)
        }
    }

    override suspend fun getFollowersCount(item: EchoMediaItem): Long? = null
}
