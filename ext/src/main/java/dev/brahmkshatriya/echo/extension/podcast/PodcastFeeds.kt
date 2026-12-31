package dev.brahmkshatriya.echo.extension.podcast

import dev.brahmkshatriya.echo.common.helpers.PagedData
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Feed.Companion.toFeedData
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Tab
import dev.brahmkshatriya.echo.common.models.Track
import kotlinx.coroutines.CancellationException
import java.util.Locale

/** Podcast-only boundary. It does not change song scoring, provider order or caching. */
internal object PodcastFeeds {
    const val SEARCH_TAB = "combine_podcast_search"
    const val HOME_TAB = "combine_podcast_home"
    private const val ALL_TAB = "combine_podcast_all"
    private val podcastTabs = setOf("podcast", "podcasts", "episode", "episodes", "episodio", "episodi", "show", "shows")
    private val mainTabs = setOf("", "all", "top")

    fun isProviderPodcast(item: EchoMediaItem): Boolean = when (item) {
        is Track -> item.type == Track.Type.Podcast ||
            item.id.startsWith("spotify:episode:") || PodcastCatalog.isEpisode(item)
        is Album -> item.type == Album.Type.Show || item.id.startsWith("spotify:show:")
        is Playlist -> item.id.startsWith("spotify:show:") || item.id.startsWith("spotify:podcast:") ||
            item.extras["type"].equals("show", true) || item.extras["type"].equals("podcast", true) ||
            PodcastCatalog.isPlaylist(item)
        else -> false
    }

    private fun podcastTab(tab: Tab) = !tab.isSort &&
        (tab.id.lowercase(Locale.ROOT) in podcastTabs || tab.title.lowercase(Locale.ROOT) in podcastTabs)

    /** Filter the actual items, including nested "more" feeds; preserve non-podcast items and pagination. */
    fun clean(shelf: Shelf): Shelf? = when (shelf) {
        is Shelf.Item -> shelf.takeUnless { isProviderPodcast(it.media) }
        is Shelf.Lists.Items -> {
            val kept = shelf.list.filterNot(::isProviderPodcast)
            if (kept.isEmpty() && shelf.list.isNotEmpty()) null
            else shelf.copy(list = kept, more = shelf.more?.let(::filter))
        }
        is Shelf.Lists.Tracks -> {
            val kept = shelf.list.filterNot(::isProviderPodcast)
            if (kept.isEmpty() && shelf.list.isNotEmpty()) null
            else shelf.copy(list = kept, more = shelf.more?.let(::filter))
        }
        is Shelf.Lists.Categories -> shelf.copy(
            list = shelf.list.map { category -> category.copy(feed = category.feed?.let(::filter)) },
            more = shelf.more?.let(::filter)
        )
        is Shelf.Category -> shelf.copy(feed = shelf.feed?.let(::filter))
    }

    private fun cleaned(data: Feed.Data<Shelf>): Feed.Data<Shelf> = data.copy(
        pagedData = data.pagedData.map { result -> result.getOrThrow().mapNotNull(::clean) },
        buttons = data.buttons?.let { buttons ->
            buttons.copy(customTrackList = buttons.customTrackList?.filterNot(::isProviderPodcast))
        }
    )

    fun filter(base: Feed<Shelf>): Feed<Shelf> {
        val tabs = base.tabs.filterNot(::podcastTab)
        return Feed(tabs) { tab ->
            if (tab != null && podcastTab(tab)) emptyList<Shelf>().toFeedData()
            else if (tabs.none { !it.isSort } && base.notSortTabs.isNotEmpty()) emptyList<Shelf>().toFeedData()
            else cleaned(base.getPagedData(tab))
        }
    }

    fun filterTracks(base: Feed<Track>): Feed<Track> = Feed(base.tabs) { tab ->
        val data = base.getPagedData(tab)
        data.copy(
            pagedData = data.pagedData.map { result -> result.getOrThrow().filterNot(::isProviderPodcast) },
            buttons = data.buttons?.let { buttons ->
                buttons.copy(customTrackList = buttons.customTrackList?.filterNot(::isProviderPodcast))
            }
        )
    }

    /**
     * Append a lazy RSS page after metadata, never before the musical first page.
     * The dedicated Home and Search tabs access RSS immediately without invoking a metadata page.
     */
    fun merge(
        base: Feed<Shelf>,
        enabled: Boolean,
        search: Boolean = false,
        append: Boolean = true,
        home: Boolean = false,
        homeExtra: (suspend () -> List<Shelf>)? = null,
        extra: suspend () -> List<Shelf>
    ): Feed<Shelf> {
        // OFF restores the metadata provider's feed verbatim, including its native tabs.
        if (!enabled) return base
        val music = filter(base)
        val main = music.notSortTabs.firstOrNull { it.id.lowercase(Locale.ROOT) in mainTabs }
            ?: music.notSortTabs.firstOrNull()
        val addAllTab = (search || home) && main == null
        val visibleTabs = if (addAllTab)
            listOf(Tab(ALL_TAB, if (Locale.getDefault().language == "it") "Tutti" else "All")) + music.tabs
        else music.tabs
        val tabs = when {
            search -> visibleTabs + Tab(SEARCH_TAB, "Podcast")
            home -> {
                // Replace the metadata provider's Podcast tab in-place, without exposing its episodes.
                val originalIndex = base.tabs.indexOfFirst(::podcastTab)
                val insertionIndex = if (originalIndex < 0) visibleTabs.size
                    else base.tabs.take(originalIndex).count { !podcastTab(it) } + if (addAllTab) 1 else 0
                visibleTabs.toMutableList().apply { add(insertionIndex, Tab(HOME_TAB, "Podcast")) }
            }
            else -> visibleTabs
        }
        suspend fun extras(loader: suspend () -> List<Shelf> = extra): List<Shelf> = try {
            loader()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        return Feed(tabs) { tab ->
            if (home && tab?.id == HOME_TAB) {
                return@Feed PagedData.Single<Shelf> { extras(homeExtra ?: extra) }
                    .toFeedData(buttons = Feed.Buttons.EMPTY)
            }
            if (search && tab?.id == SEARCH_TAB) {
                return@Feed PagedData.Single<Shelf> { extras() }.toFeedData()
            }
            val effective = if (tab?.id == ALL_TAB) null else tab
            val data = music.getPagedData(effective)
            if (!append || effective != null && effective != main) data
            else data.copy(pagedData = PagedData.Concat(data.pagedData, PagedData.Single<Shelf> { extras() }))
        }
    }
}
