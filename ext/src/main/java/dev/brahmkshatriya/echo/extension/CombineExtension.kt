package dev.brahmkshatriya.echo.extension

import dev.brahmkshatriya.echo.common.MusicExtension
import dev.brahmkshatriya.echo.common.clients.AlbumClient
import dev.brahmkshatriya.echo.common.clients.ArtistClient
import dev.brahmkshatriya.echo.common.clients.ExtensionClient
import dev.brahmkshatriya.echo.common.clients.FollowClient
import dev.brahmkshatriya.echo.common.clients.HideClient
import dev.brahmkshatriya.echo.common.clients.HomeFeedClient
import dev.brahmkshatriya.echo.common.clients.LibraryFeedClient
import dev.brahmkshatriya.echo.common.clients.LikeClient
import dev.brahmkshatriya.echo.common.clients.PlaylistClient
import dev.brahmkshatriya.echo.common.clients.PlaylistEditClient
import dev.brahmkshatriya.echo.common.clients.RadioClient
import dev.brahmkshatriya.echo.common.clients.SaveClient
import dev.brahmkshatriya.echo.common.clients.SearchFeedClient
import dev.brahmkshatriya.echo.common.clients.ShareClient
import dev.brahmkshatriya.echo.common.clients.TrackClient
import dev.brahmkshatriya.echo.common.models.Album
import dev.brahmkshatriya.echo.common.models.Artist
import dev.brahmkshatriya.echo.common.models.EchoMediaItem
import dev.brahmkshatriya.echo.common.models.Feed
import dev.brahmkshatriya.echo.common.models.Playlist
import dev.brahmkshatriya.echo.common.models.Radio
import dev.brahmkshatriya.echo.common.models.Shelf
import dev.brahmkshatriya.echo.common.models.Streamable
import dev.brahmkshatriya.echo.common.models.Track
import dev.brahmkshatriya.echo.common.providers.MusicExtensionsProvider
import dev.brahmkshatriya.echo.common.settings.Setting
import dev.brahmkshatriya.echo.common.settings.SettingCategory
import dev.brahmkshatriya.echo.common.settings.SettingOnClick
import dev.brahmkshatriya.echo.common.settings.SettingList
import dev.brahmkshatriya.echo.common.settings.SettingSwitch
import dev.brahmkshatriya.echo.common.settings.SettingTextInput
import dev.brahmkshatriya.echo.common.settings.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.Normalizer
import java.util.Locale

open class CombineExtension : ExtensionClient, MusicExtensionsProvider,
    HomeFeedClient, SearchFeedClient, TrackClient,
    AlbumClient, ArtistClient, PlaylistClient, PlaylistEditClient,
    SaveClient, LikeClient, ShareClient, FollowClient, HideClient, RadioClient,
    LibraryFeedClient {

    companion object {
        const val COMBINE_ID = "echo_combine"
        const val KEY_METADATA_EXT = "metadata_extension"
        const val KEY_STREAM_EXT = "stream_extension"
        const val KEY_FIRST_AVAILABLE = "first_available"
        const val KEY_DIAGNOSTICS = "combine_diagnostics"
        private const val STREAM_EXT_ID = "stream_ext_id"
        private const val ORIGINAL_STREAM = "combine_original_stream"
        private const val PROVIDER_STREAMS = "combine_provider_streams"
        private const val DEFERRED_PROVIDER = "combine_deferred_provider"
        private const val MATCH_TRACK = "combine_match_track"

        private val AUDIO_EXTENSION = Regex("\\.(?:m4a|mp3|flac|ogg|opus|wav|aac)$", RegexOption.IGNORE_CASE)
        private val FEATURE_BRACKETS = Regex("[\\[(]\\s*(?:feat\\.?|ft\\.?|featuring|with)\\s+[^\\])]*[\\])]", RegexOption.IGNORE_CASE)
        private val FEATURE_SUFFIX = Regex("\\s+(?:feat\\.?|ft\\.?|featuring)\\s+.*?(?=\\s[-–—]\\s|[\\[(]|$)", RegexOption.IGNORE_CASE)
    }

    private lateinit var settings: Settings
    private val diagnosticEvents = ArrayDeque<String>()
    private val significantErrors = ArrayDeque<String>()
    private val diagnosticCounts = linkedMapOf<String, Long>()
    private val diagnosticTracks = mutableSetOf<String>()
    private val activeRequests = linkedMapOf<Long, Pair<String, Long>>()
    private var requestSequence = 0L
    private var peakRequests = 0
    private var sessionStarted = System.currentTimeMillis()
    private data class SearchKey(val provider: MusicExtension, val metadataProvider: String?, val id: String,
        val title: String, val artists: List<String>, val duration: String, val isrc: String, val download: Boolean)
    private data class SearchEntry(val candidate: Track, val created: Long)
    private val searchCache = LinkedHashMap<SearchKey, SearchEntry>(128, 0.75f, true)
    private class SearchGate {
        val mutex = Mutex()
        var users = 0
    }
    private val searchGates = mutableMapOf<SearchKey, SearchGate>()
    private val metadataGate = Mutex()
    private var metadataCooldownUntil = 0L

    private fun count(key: String) {
        if (settings.getBoolean(KEY_DIAGNOSTICS) != true) return
        synchronized(diagnosticEvents) { diagnosticCounts[key] = (diagnosticCounts[key] ?: 0L) + 1L }
    }

    private fun errorCategory(e: Throwable): String {
        val causes = generateSequence(e) { it.cause }.take(8).toList()
        return when {
            causes.any { it is kotlinx.coroutines.TimeoutCancellationException } -> "coroutine timeout"
            causes.any { it is CancellationException } -> "cancellation"
            causes.any { it.javaClass.simpleName == "SpotifyAuthenticationUnavailable" || it.message?.contains("Spotify authentication temporarily unavailable", true) == true || it.message?.contains("Failed to fetch valid Spotify secrets from site", true) == true } -> "authentication"
            causes.any { it is java.net.SocketTimeoutException || it is java.util.concurrent.TimeoutException } -> "network timeout"
            causes.any { it is java.io.IOException } -> "network or I/O"
            else -> "unclassified"
        }
    }

    private fun significantError(kind: String, id: Long, started: Long, e: Throwable) {
        val category = errorCategory(e)
        val types = generateSequence(e) { it.cause }.take(8).joinToString(" <- ") { it.javaClass.simpleName }
        synchronized(diagnosticEvents) {
            if (significantErrors.size >= 30) significantErrors.removeFirst()
            significantErrors.addLast("${System.currentTimeMillis()} REQ-$id $kind category=$category types=$types elapsedMs=${(System.nanoTime() - started) / 1000000}")
        }
        count("errors classified $category")
    }

    private suspend fun <T> observe(kind: String, block: suspend () -> T): T {
        if (settings.getBoolean(KEY_DIAGNOSTICS) != true) return block()
        val started = System.nanoTime()
        val id = synchronized(diagnosticEvents) {
            (++requestSequence).also {
                activeRequests[it] = kind to started
                peakRequests = maxOf(peakRequests, activeRequests.size)
            }
        }
        count("$kind requests")
        trace("REQ-$id $kind START")
        try {
            return block().also { count("$kind success"); trace("REQ-$id $kind SUCCESS") }
        } catch (e: CancellationException) {
            count("$kind cancelled")
            if (e is kotlinx.coroutines.TimeoutCancellationException) {
                count("$kind timeout")
                significantError(kind, id, started, e)
            }
            trace("REQ-$id $kind CANCELLED type=${e.javaClass.simpleName}")
            throw e
        } catch (e: Exception) {
            count("$kind errors")
            significantError(kind, id, started, e)
            trace("REQ-$id $kind ERROR types=" + generateSequence(e as Throwable?) { it.cause }.take(5).joinToString(" <- ") { it.javaClass.simpleName })
            throw e
        } finally {
            synchronized(diagnosticEvents) { activeRequests.remove(id) }
            trace("REQ-$id $kind END elapsedMs=${(System.nanoTime() - started) / 1000000}")
        }
    }

    private suspend fun loadMetadataGuarded(provider: String, client: TrackClient, track: Track, isDownload: Boolean): Track {
        // Only Spotify's known temporary authentication failures are eligible.
        if (!provider.equals("spotify", ignoreCase = true)) return client.loadTrack(track, isDownload)
        return metadataGate.withLock {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val remaining = metadataCooldownUntil - System.nanoTime()
            if (metadataCooldownUntil != 0L && remaining > 0) {
                count("metadata spotify cooldown blocked")
                return@withLock metadataFallback(track, java.io.IOException("Spotify authentication temporarily unavailable (cooldown)"))
            }
            try {
                val loaded = observe("metadata spotify remote") { client.loadTrack(track, isDownload) }
                if (metadataCooldownUntil != 0L) {
                    count("metadata spotify recovered")
                    trace("metadata RECOVERED provider=spotify")
                }
                metadataCooldownUntil = 0L
                loaded
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val causes = generateSequence(e as Throwable?) { it.cause }.take(8).toList()
                causes.filterIsInstance<CancellationException>().firstOrNull()?.let { throw it }
                if (causes.none {
                    it.javaClass.simpleName == "SpotifyAuthenticationUnavailable" ||
                        it.message?.contains("Spotify authentication temporarily unavailable", ignoreCase = true) == true ||
                        it.message?.contains("Failed to fetch valid Spotify secrets from site", ignoreCase = true) == true
                }) {
                    trace("metadata FAILURE provider=spotify track=${track.id} category=${errorCategory(e)} fallback=false")
                    throw e
                }
                metadataCooldownUntil = System.nanoTime() + 15_000_000_000L
                count("metadata spotify authentication failures")
                trace("metadata AUTH_FAILURE provider=spotify cooldownMs=15000")
                metadataFallback(track, e)
            }
        }
    }

    private fun metadataFallback(track: Track, error: Exception): Track {
        if (track.id.isBlank() || track.title.isBlank() || track.artists.none { it.name.isNotBlank() }) {
            count("metadata spotify fallback rejected")
            trace("metadata FALLBACK_REJECTED provider=spotify insufficient metadata")
            throw error
        }
        count("metadata spotify fallback used")
        trace("metadata FALLBACK provider=spotify track=${track.id}")
        return track.copy(streamables = emptyList())
    }

    private fun freshDiagnosticReport(): String = synchronized(diagnosticEvents) {
        buildString {
            appendLine("Combine Diagnostic Report v1.0.6-dev.2")
            appendLine("Recent significant errors (${significantErrors.size}/30)")
            significantErrors.forEach { appendLine(it) }
            appendLine("Session seconds: ${(System.currentTimeMillis() - sessionStarted) / 1000}")
            appendLine("Unique tracks loaded: ${diagnosticTracks.size}")
            appendLine("Active requests: ${activeRequests.size}; peak: $peakRequests")
            diagnosticCounts.forEach { (key, value) -> appendLine("$key: $value") }
            activeRequests.forEach { (id, value) -> appendLine("REQ-$id ${value.first} activeMs=${(System.nanoTime() - value.second) / 1000000}") }
            appendLine("Recent events (${diagnosticEvents.size}/200)")
            append(diagnosticEvents.joinToString("\n"))
        }
    }
    @Volatile private var diagnosticActionStatus: String? = null
    protected open suspend fun copyDiagnosticReport(report: String): Boolean = false
    protected open suspend fun exportDiagnosticReport(report: String): String? = null

    private suspend fun runDiagnosticAction(export: Boolean) {
        if (settings.getBoolean(KEY_DIAGNOSTICS) != true) return
        val report = freshDiagnosticReport()
        diagnosticActionStatus = if (export) {
            exportDiagnosticReport(report)?.let { DiagnosticLabels.text("Diagnostic report saved:") + " " + it }
                ?: DiagnosticLabels.text("Export unavailable. Use copy or the report text field.")
        } else {
            if (copyDiagnosticReport(report)) DiagnosticLabels.text("Diagnostic report copied.")
            else DiagnosticLabels.text("Copy unavailable. Use the report text field.")
        }
    }

    override fun setSettings(settings: Settings) {
        this.settings = settings
    }

    private fun developerLabel(): String = when (Locale.getDefault().language.lowercase(Locale.ROOT)) {
        "it" -> "Sviluppatore"
        "fr" -> "Développeur"
        "es" -> "Desarrollador"
        "de" -> "Entwickler"
        "pt" -> "Desenvolvedor"
        "ru" -> "Разработчик"
        "pl" -> "Deweloper"
        "tr" -> "Geliştirici"
        "ja" -> "開発者"
        "zh" -> "开发者"
        "ko" -> "개발자"
        "ar" -> "المطور"
        else -> "Developer"
    }

    override suspend fun getSettingItems(): List<Setting> {
        val extensions = awaitExtensions()
        val extIds = extensions.map { it.id }
        val extNames = extensions.map { it.name }

        val metadataId = if (extensions.isEmpty()) null else getMetadataExtension().id
        val streamExtensions = extensions.filter { it.id != metadataId }
        val altIds = listOf("none") + streamExtensions.map { it.id }
        val altNames = listOf(Localization.text("None")) + streamExtensions.map { it.name }

        val settingsList = mutableListOf<Setting>(
            SettingList(
                Localization.text("Metadata Extension"),
                KEY_METADATA_EXT,
                Localization.text("Extension to use for metadata (search, feed, album info, etc.)"),
                extNames,
                extIds,
                0
            ),
            SettingSwitch(
                Localization.text("Priority Mode"),
                KEY_FIRST_AVAILABLE,
                Localization.text("Search providers in priority order and stop at the first valid match. Disable to search all configured providers."),
                false
            ),
            SettingList(
                Localization.text("Preferred Stream Extension"),
                KEY_STREAM_EXT,
                Localization.text("The primary extension to use for audio streaming"),
                altNames,
                altIds,
                0
            )
        )

        val developer = mutableListOf<Setting>(
            SettingSwitch(Localization.text("Diagnostic Mode (DEV)"), KEY_DIAGNOSTICS, Localization.text("Log provider searches, timing and source loads; include search details in errors"), false)
        )
        if (settings.getBoolean(KEY_DIAGNOSTICS) == true) {
            val report = freshDiagnosticReport()
            settings.putString("combine_diagnostic_report", report)
            developer.add(SettingTextInput(
                Localization.text("Diagnostic Report"),
                "combine_diagnostic_report",
                diagnosticActionStatus ?: Localization.text("Open, select all and copy diagnostic logs."),
                report
            ))
            developer.add(SettingOnClick(DiagnosticLabels.text("Copy diagnostic report"), "combine_copy_diagnostic_report",
                DiagnosticLabels.text("Copy the latest complete report to the clipboard")) { runDiagnosticAction(false) })
            developer.add(SettingOnClick(DiagnosticLabels.text("Export diagnostic report (.txt)"), "combine_export_diagnostic_report",
                DiagnosticLabels.text("Save the latest report in Downloads (Android 10+)")) { runDiagnosticAction(true) })
        }

        var lastKey = KEY_STREAM_EXT
        val suffixes = listOf("2nd", "3rd", "4th", "5th", "6th", "7th", "8th", "9th", "10th")
        for (i in suffixes.indices) {
            val value = runCatching { settings.getString(lastKey) }.getOrNull()
            if (value != null && value != "none") {
                val currentKey = "${KEY_STREAM_EXT}_${i + 1}"
                settingsList.add(
                    SettingList(
                        Localization.alternative(i + 2),
                        currentKey,
                        Localization.text("Backup extension if the previous ones fail to find the track"),
                        altNames,
                        altIds,
                        0
                    )
                )
                lastKey = currentKey
            } else {
                break
            }
        }

        settingsList.add(SettingCategory(developerLabel(), "combine_group_developer", developer))
        return settingsList
    }

    // --- MusicExtensionsProvider ---

    override val requiredMusicExtensions: List<String> = emptyList()

    private val extensionsFlow = MutableStateFlow<List<MusicExtension>?>(null)

    override fun setMusicExtensions(extensions: List<MusicExtension>) {
        extensionsFlow.value = extensions.filter { it.id != COMBINE_ID && it.isEnabled }
    }

    private suspend fun awaitExtensions(): List<MusicExtension> =
        extensionsFlow.first { it != null }!!

    private suspend fun getMetadataExtension(): MusicExtension {
        return getSelectedExtension(KEY_METADATA_EXT)
    }

    private suspend fun getStreamExtensions(): List<MusicExtension> {
        val metaExt = getMetadataExtension()
        val exts = awaitExtensions().filter { it.id != metaExt.id }
        val result = mutableListOf<MusicExtension>()

        fun findExt(id: String?): MusicExtension? {
            if (id == null || id == "none") return null
            return exts.find { it.id == id || it.name == id }
        }

        // Migration
        val selectedSet = runCatching { settings.getStringSet(KEY_STREAM_EXT) }.getOrNull()
        if (!selectedSet.isNullOrEmpty()) {
            return exts.filter { it.id in selectedSet }
        }

        // Priority Chain: Preferred -> 2nd -> ...
        for (i in 0..9) {
            val key = if (i == 0) KEY_STREAM_EXT else "${KEY_STREAM_EXT}_$i"
            val id = runCatching { settings.getString(key) }.getOrNull()
            if (id == null || id == "none") break
            findExt(id)?.let { result.add(it) }
        }

        return result.distinctBy { it.id }
    }

    private suspend fun getSelectedExtension(key: String): MusicExtension {
        val exts = awaitExtensions()
        val selectedValue = runCatching { settings.getString(key) }.getOrNull()

        if (selectedValue == null) {
            val setValues = runCatching { settings.getStringSet(key) }.getOrNull()
            if (!setValues.isNullOrEmpty()) {
                val match = exts.find { it.id in setValues }
                if (match != null) return match
            }
            return exts.firstOrNull() ?: throw Exception(Localization.text("No music extensions installed"))
        }

        val match = exts.find { it.id == selectedValue || it.name == selectedValue }
        if (match != null) return match

        val index = selectedValue.toIntOrNull()
        if (index != null && index in exts.indices) {
            return exts[index]
        }

        return exts.firstOrNull() ?: throw Exception(Localization.text("No music extensions installed"))
    }

    @Suppress("UNCHECKED_CAST")
    private suspend inline fun <reified T> MusicExtension.client(): T {
        return instance.value().getOrThrow() as T
    }

    private suspend inline fun <reified T> MusicExtension.clientOrNull(): T? {
        return instance.value().getOrNull() as? T
    }

    override suspend fun loadHomeFeed(): Feed<Shelf> = getMetadataExtension().client<HomeFeedClient>().loadHomeFeed()

    override suspend fun loadLibraryFeed(): Feed<Shelf> {
        val client = getMetadataExtension().clientOrNull<LibraryFeedClient>()
            ?: throw Exception(Localization.text("The selected metadata extension does not support the Library feed."))
        return client.loadLibraryFeed()
    }

    override suspend fun loadSearchFeed(query: String): Feed<Shelf> = getMetadataExtension().client<SearchFeedClient>().loadSearchFeed(query)

    private fun trace(message: String) {
        if (settings.getBoolean(KEY_DIAGNOSTICS) == true) {
            val event = "${System.currentTimeMillis()} $message"
            synchronized(diagnosticEvents) {
                diagnosticEvents.addLast(event)
                while (diagnosticEvents.size > 200) diagnosticEvents.removeFirst()
            }
            println("CombineDEV $event")
        }
    }

    override suspend fun loadTrack(track: Track, isDownload: Boolean): Track = observe("track") {
        loadTrackInternal(track, isDownload).also {
            if (settings.getBoolean(KEY_DIAGNOSTICS) == true) synchronized(diagnosticEvents) { diagnosticTracks.add(track.id) }
        }
    }

    private suspend fun loadTrackInternal(track: Track, isDownload: Boolean): Track {
        val metaExt = getMetadataExtension()
        val metaClient = metaExt.client<TrackClient>()
        val metaStarted = System.nanoTime()
        trace("metadata START track=${track.id}")
        val metaTrack = observe("metadata ${metaExt.id}") { loadMetadataGuarded(metaExt.id, metaClient, track, isDownload) }
        trace("metadata END elapsedMs=${(System.nanoTime() - metaStarted) / 1000000}")

        val streamExts = getStreamExtensions()
        val isFirstAvailable = settings.getBoolean(KEY_FIRST_AVAILABLE) == true

        trace("track=${metaTrack.id} priority=$isFirstAvailable configured=${streamExts.joinToString { it.id }}")
        val diagnostics = if (settings.getBoolean(KEY_DIAGNOSTICS) == true) mutableListOf<String>() else null
        diagnostics?.add("Selected: " + streamExts.joinToString(" -> ") { it.name })
        val allStreamables = if (isFirstAvailable) {
            selectFirstFound(metaTrack, streamExts, isDownload, diagnostics)
        } else {
            searchClassic(metaTrack, streamExts, isDownload, diagnostics)
        }.let { streams ->
            // Echo sorts by quality: compact ranks preserve provider priority without overflow.
            streams.mapIndexed { index, stream -> stream.copy(quality = streams.size - index) }
        }

        if (streamExts.isEmpty()) {
            throw IllegalStateException(
                "Combine: no audio providers selected. Configure Preferred Stream Extension " +
                    "and, optionally, alternative providers in Combine settings."
            )
        }
        if (allStreamables.isEmpty() && diagnostics != null) throw IllegalStateException("Combine diagnostics:\n" + diagnostics.joinToString("\n").take(4000))
        return metaTrack.copy(streamables = allStreamables)
    }

    // Shared across Classic track loads, not used by Priority Mode.
    private val classicSearchSlots = Semaphore(4)

    private suspend fun searchClassic(
        metaTrack: Track, exts: List<MusicExtension>, isDownload: Boolean,
        diagnostics: MutableList<String>?
    ): List<Streamable> = coroutineScope {
        trace("classic START providers=${exts.size} concurrency=4")
        val results = exts.map { ext ->
            async {
                findTrackInStreamExtension(metaTrack, ext, isDownload, diagnostics, classic = true)
                    ?.streamables.orEmpty().sortedByDescending { it.quality }
            }
        }.awaitAll().flatten()
        trace("classic END providers=${exts.size} streams=${results.size}")
        results
    }

    private suspend fun selectFirstFound(
        metaTrack: Track,
        exts: List<MusicExtension>,
        isDownload: Boolean,
        diagnostics: MutableList<String>? = null
    ): List<Streamable> {
        for (ext in exts) {
            val started = System.nanoTime()
            trace("search START track=${metaTrack.id} provider=${ext.id}")
            val streams = findTrackInStreamExtension(metaTrack, ext, isDownload, diagnostics)?.streamables
            trace("search END provider=${ext.id} found=${!streams.isNullOrEmpty()} elapsedMs=${(System.nanoTime() - started) / 1000000}")
            if (!streams.isNullOrEmpty()) {
                val matchData = Json.encodeToString(metaTrack.copy(streamables = emptyList()))
                val alternatives = exts.filter { it.id != ext.id }.map { alternative ->
                    Streamable.server(
                        "combine-deferred:${alternative.id}:${metaTrack.id}", 0, alternative.name,
                        mapOf(STREAM_EXT_ID to alternative.id, DEFERRED_PROVIDER to "true", MATCH_TRACK to matchData)
                    )
                }
                val servers = metaTrack.copy(streamables = streams).servers
                trace("priority STOP provider=${ext.id} menu=${listOf(ext.id) + exts.filter { it.id != ext.id }.map { it.id }}")
                return listOf(providerServer(ext, servers)) + alternatives
            }
        }
        return emptyList()
    }

    override suspend fun loadStreamableMedia(streamable: Streamable, isDownload: Boolean): Streamable.Media = observe("media ${streamable.extras[STREAM_EXT_ID]}") {
        loadMediaInternal(streamable, isDownload)
    }

    private suspend fun loadMediaInternal(streamable: Streamable, isDownload: Boolean): Streamable.Media {
        val extensions = getStreamExtensions()
        val index = extensions.indexOfFirst { it.id == streamable.extras[STREAM_EXT_ID] }
        require(index >= 0) { "Stream has no configured audio provider. Reload the track and check Combine settings." }
        val provider = extensions[index]
        trace("media REQUEST provider=${provider.id} deferred=${streamable.extras[DEFERRED_PROVIDER]} server=${streamable.id}")
        if (streamable.extras[DEFERRED_PROVIDER] == "true") {
            val metadata = Json.decodeFromString<Track>(requireNotNull(streamable.extras[MATCH_TRACK]))
            val started = System.nanoTime()
            trace("deferred search START track=${metadata.id} provider=${provider.id}")
            val found = findTrackInStreamExtension(metadata, provider, isDownload, deferred = true)?.servers.orEmpty()
            trace("deferred search END provider=${provider.id} count=${found.size} elapsedMs=${(System.nanoTime() - started) / 1000000}")
            require(found.isNotEmpty()) { "Combine: '${provider.name}' could not find '${metadata.title}'." }
            return loadProviderSources(provider, found, isDownload)
        }
        streamable.extras[PROVIDER_STREAMS]?.let { encoded ->
            return loadProviderSources(provider, Json.decodeFromString<List<Streamable>>(encoded), isDownload)
        }
        val nativeStream = unwrapStream(streamable)
        val primaryFailure = try {
            return extensions[index].client<TrackClient>().loadStreamableMedia(nativeStream, isDownload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            error
        }
        val matchTrack = streamable.extras[MATCH_TRACK]?.let { encoded ->
            tryProvider { Json.decodeFromString<Track>(encoded) }
        }
        if (matchTrack != null) {
            for (extension in extensions.filterIndexed { i, _ -> i != index }) {
                val matched = findTrackInStreamExtension(matchTrack, extension, isDownload) ?: continue
                for (candidate in matched.servers.sortedByDescending { it.quality }) {
                    val media = tryProvider {
                        extension.client<TrackClient>().loadStreamableMedia(unwrapStream(candidate), isDownload)
                    }
                    if (media != null) return media
                }
            }
        }
        throw IllegalStateException(
            "Combine: selected provider '${extensions[index].name}' failed and no matching alternative resolved. " +
                "Cause: ${primaryFailure.javaClass.simpleName}",
            primaryFailure
        )
    }

    private fun providerServer(provider: MusicExtension, streams: List<Streamable>): Streamable {
        val sorted = streams.sortedByDescending { it.quality }
        return Streamable.server(sorted.first().id, 0, provider.name, mapOf(
            STREAM_EXT_ID to provider.id,
            PROVIDER_STREAMS to Json.encodeToString(sorted)
        ))
    }

    private suspend fun loadProviderSources(
        provider: MusicExtension, streams: List<Streamable>, isDownload: Boolean
    ): Streamable.Media {
        val client = provider.client<TrackClient>()
        val started = System.nanoTime()
        trace("sources START provider=${provider.id} nativeServers=${streams.size}")
        try {
            var firstFailure: Exception? = null
            val media = streams.sortedByDescending { it.quality }.mapNotNull { stream ->
                val native = unwrapStream(stream)
                val sourceStarted = System.nanoTime()
                trace("native START provider=${provider.id} quality=${native.quality} title=${native.title}")
                val loaded = try {
                    observe("native ${provider.id}") { client.loadStreamableMedia(native, isDownload) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    generateSequence(e as Throwable?) { it.cause }.take(8)
                        .filterIsInstance<CancellationException>().firstOrNull()?.let { throw it }
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (firstFailure == null) firstFailure = e
                    count("native ${provider.id} isolated failures")
                    trace("native ISOLATED provider=${provider.id} quality=${native.quality} category=${errorCategory(e)}")
                    return@mapNotNull null
                }
                trace("native END provider=${provider.id} elapsedMs=${(System.nanoTime() - sourceStarted) / 1000000}")
                if (loaded is Streamable.Media.Server && !loaded.merged) {
                    loaded.copy(sources = loaded.sources.mapIndexed { index, source ->
                        val single = loaded.sources.size == 1
                        val quality = if (source.quality == 0 && single) native.quality else source.quality
                        val title = source.title?.takeIf { it.isNotBlank() && it != "Quality 0" && it != "Qualità 0" }
                            ?: native.title?.takeIf { single && it.isNotBlank() && it != "Quality 0" && it != "Qualità 0" }
                            ?: if (quality == 0) Localization.numbered("Audio source {number}", index + 1) else Localization.numbered("Quality {number}", quality)
                        trace("source provider=${provider.id} type=${source.javaClass.simpleName} quality=$quality title=$title")
                        when (source) {
                            is Streamable.Source.Http -> source.copy(quality = quality, title = title)
                            is Streamable.Source.Raw -> source.copy(quality = quality, title = title)
                        }
                    })
                } else loaded
            }
            if (media.isEmpty() && firstFailure != null) throw firstFailure!!
            if (firstFailure != null && media.isNotEmpty()) {
                count("media ${provider.id} partial recovery")
                trace("sources PARTIAL_RECOVERY provider=${provider.id} successfulServers=${media.size}")
            }
            if (media.size == 1) return media.single()
            val servers = media.map { it as? Streamable.Media.Server
                ?: error("Combine: '${provider.name}' returned a non-audio server") }
            require(servers.none { it.merged }) { "Combine: cannot combine merged sources from '${provider.name}'" }
            return Streamable.Media.Server(servers.flatMap { it.sources }, merged = false)
        } finally {
            trace("sources END provider=${provider.id} elapsedMs=${(System.nanoTime() - started) / 1000000}")
        }
    }

    private fun unwrapStream(stream: Streamable): Streamable = stream.extras[ORIGINAL_STREAM]?.let {
        Json.decodeFromString<Streamable>(it)
    } ?: stream.copy(extras = stream.extras - STREAM_EXT_ID)

    private fun wrapStreams(loaded: Track, metadata: Track, extensionId: String, providerName: String): Track {
        val matchData = Json.encodeToString(Track(metadata.id, metadata.title, artists = metadata.artists, duration = metadata.duration, isrc = metadata.isrc))
        return loaded.copy(streamables = loaded.streamables.map { stream ->
            stream.copy(
                title = providerName + (stream.title?.takeIf { it.isNotBlank() }?.let { " ☆ $it" } ?: ""),
                extras = stream.extras + mapOf(
                STREAM_EXT_ID to extensionId,
                ORIGINAL_STREAM to Json.encodeToString(stream),
                MATCH_TRACK to matchData
            ))
        })
    }

    override suspend fun loadFeed(track: Track): Feed<Shelf>? = getMetadataExtension().client<TrackClient>().loadFeed(track)

    // Register waiters before suspending so cancellation cannot orphan a lock.
    private suspend fun <T> coordinated(key: SearchKey, classic: Boolean, block: suspend () -> T): T {
        val gate = synchronized(searchGates) {
            searchGates.getOrPut(key) { SearchGate() }.also { it.users++ }
        }
        try {
            val start = System.nanoTime()
            val busy = !gate.mutex.tryLock()
            if (busy) {
                count("search cache gate waits")
                gate.mutex.lock()
            }
            try {
                if (busy) trace("search CACHE_WAIT provider=${key.provider.id} elapsedMs=${(System.nanoTime() - start) / 1_000_000}")
                if (!classic) return block()
                // A duplicate waiting on its key must never occupy a Classic slot.
                val queued = System.nanoTime()
                classicSearchSlots.acquire()
                return try {
                    trace("classic SLOT_WAIT provider=${key.provider.id} elapsedMs=${(System.nanoTime() - queued) / 1_000_000}")
                    block()
                } finally {
                    classicSearchSlots.release()
                }
            } finally {
                gate.mutex.unlock()
            }
        } finally {
            synchronized(searchGates) {
                gate.users--
                if (gate.users == 0) searchGates.remove(key)
            }
        }
    }

    private suspend fun searchWithCache(metaTrack: Track, streamExt: MusicExtension, isDownload: Boolean,
        diagnostics: MutableList<String>?, deadline: Long, key: SearchKey): Track? {
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val entry = synchronized(searchCache) {
            val found = searchCache[key]
            if (found != null && System.nanoTime() - found.created >= 300_000_000_000L) {
                searchCache.remove(key)
                null
            } else found
        }
        if (entry != null) {
            val loaded = tryProvider { streamExt.client<TrackClient>().loadTrack(entry.candidate, isDownload) }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (loaded != null && loaded.servers.isNotEmpty() && loaded.id == entry.candidate.id && matches(entry.candidate, metaTrack, streamExt.id)) {
                count("search cache hits")
                trace("search CACHE_HIT provider=${streamExt.id}")
                return wrapStreams(loaded, metaTrack, streamExt.id, streamExt.name)
            }
            synchronized(searchCache) { searchCache.remove(key) }
            count("search cache invalidations")
        }
        count("search cache misses")
        val result = findTrackInternal(metaTrack, streamExt, isDownload, diagnostics, deadline) { matched ->
            // Cache the validated search identity, not rewritten provider metadata.
            val candidate = Track(matched.id, matched.title,
                artists = matched.artists.map { Artist(it.id, it.name) }, duration = matched.duration, isrc = matched.isrc)
            synchronized(searchCache) {
                searchCache[key] = SearchEntry(candidate, System.nanoTime())
                if (searchCache.size > 128) {
                    val iterator = searchCache.entries.iterator()
                    iterator.next()
                    iterator.remove()
                    count("search cache evictions")
                }
            }
            count("search cache stores")
            trace("search CACHE_STORE_VALIDATED provider=${streamExt.id}")
        }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        return result
    }

    internal open fun discoveryTimeNanos(): Long = System.nanoTime()

    private suspend fun findTrackInStreamExtension(metaTrack: Track, streamExt: MusicExtension, isDownload: Boolean, diagnostics: MutableList<String>? = null, deferred: Boolean = false, classic: Boolean = false): Track? {
        val key = SearchKey(streamExt, settings.getString(KEY_METADATA_EXT), metaTrack.id, normalize(cleanTitle(metaTrack.title)),
            metaTrack.artists.map { normalize(it.name) }.sorted(), metaTrack.duration.toString(),
            metaTrack.isrc.orEmpty().replace("-", "").trim().uppercase(Locale.ROOT), isDownload)
        if (!classic) return timedSearch(metaTrack, streamExt, isDownload, diagnostics, deferred, key, coordinatedAlready = false)
        return coordinated(key, classic) {
            timedSearch(metaTrack, streamExt, isDownload, diagnostics, deferred, key)
        }
    }

    private suspend fun timedSearch(metaTrack: Track, streamExt: MusicExtension, isDownload: Boolean,
        diagnostics: MutableList<String>?, deferred: Boolean, key: SearchKey, coordinatedAlready: Boolean = true): Track? = observe("search ${streamExt.id}") {
        val started = System.nanoTime()
        try {
            val budget = if (deferred) 12000L else 6000L
            // Echo Fluid may cancel the entire manual switch at six seconds.
            // Stop starting speculative work early, but allow an active match to finish.
            val discoveryMs = if (deferred && !isDownload) 4000L else budget
            val deadline = discoveryTimeNanos() + discoveryMs * 1_000_000L
            trace("search BUDGET provider=${streamExt.id} deferred=$deferred timeoutMs=$budget discoveryMs=$discoveryMs")
            kotlinx.coroutines.withTimeout(budget) {
                if (coordinatedAlready) searchWithCache(metaTrack, streamExt, isDownload, diagnostics, deadline, key)
                else coordinated(key, false) {
                    searchWithCache(metaTrack, streamExt, isDownload, diagnostics, deadline, key)
                }
            }.also {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                count("search ${streamExt.id} ${if (it == null) "unresolved" else "found"}")
                trace("search RESULT provider=${streamExt.id} found=${it != null}")
            }
        } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
            // An inner timeout leaves this coroutine active; a parent timeout does not.
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                count("search ${streamExt.id} external timeout")
                trace("search EXTERNAL_TIMEOUT provider=${streamExt.id} elapsedMs=${(System.nanoTime() - started) / 1000000}")
                throw error
            }
            count("search ${streamExt.id} provider timeout")
            trace("search PROVIDER_TIMEOUT provider=${streamExt.id} elapsedMs=${(System.nanoTime() - started) / 1000000}")
            diagnostics?.add("[${streamExt.name}] Provider search timed out")
            null
        }
    }

    private suspend fun findTrackInternal(metaTrack: Track, streamExt: MusicExtension, isDownload: Boolean, diagnostics: MutableList<String>?, deadline: Long, onMatch: (Track) -> Unit): Track? = tryProvider {
        fun note(message: String) { diagnostics?.let { synchronized(it) { it.add("[${streamExt.name}] $message") } } }
        note("Starting provider search")
        suspend fun <T> diagnose(operation: String, block: suspend () -> T): T? {
            return try {
                val started = System.nanoTime()
                trace("search PHASE_START provider=${streamExt.id} phase=$operation")
                try { block() } finally {
                    trace("search PHASE_END provider=${streamExt.id} phase=$operation elapsedMs=${(System.nanoTime() - started) / 1000000}")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                generateSequence(error as Throwable?) { it.cause }.take(8)
                    .filterIsInstance<CancellationException>().firstOrNull()?.let { throw it }
                val chain = generateSequence(error as Throwable?) { it.cause }
                    .take(4)
                    .joinToString(" <- ") { cause ->
                        val type = cause.javaClass.simpleName.ifBlank { cause.javaClass.name }
                        val detail = cause.message?.replace(Regex("\\s+"), " ")?.take(160) ?: "(no message)"
                        "$type: $detail"
                    }
                note("$operation FAILED: $chain")
                null
            }
        }
        val searchClient = streamExt.client<SearchFeedClient>()
        val trackClient = streamExt.client<TrackClient>()
        val artistName = metaTrack.artists.firstOrNull()?.name.orEmpty()
        val title = cleanTitle(metaTrack.title)
        val albumTitle = metaTrack.album?.title.orEmpty()
        val queries = listOf(
            "$title $artistName",
            title,
            "$albumTitle $artistName",
            albumTitle,
            title.substringBeforeLast(" - ", title),
            artistName
        ).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val seenTracks = mutableSetOf<String>()
        val checkedCandidates = mutableSetOf<String>()
        val albums = linkedMapOf<String, Pair<Int, Album>>()
        val wantedAlbum = normalize(albumTitle)
        val wantedTitle = normalize(title)
        val wantedArtists = metaTrack.artists.map { normalize(it.name) }.filter { it.isNotBlank() }.toSet()
        fun collectAlbum(album: Album) {
            val name = normalize(album.title)
            val score = when {
                name.isBlank() -> return
                name == wantedAlbum -> 4
                name == wantedTitle -> 3
                wantedAlbum.length >= 5 && (name.startsWith("$wantedAlbum ") ||
                    (name.length >= 5 && wantedAlbum.startsWith("$name "))) -> 2
                album.artists.any { normalize(it.name) in wantedArtists } -> 1
                else -> 0
            }
            if ((albums[album.id]?.first ?: -1) >= score) return
            albums[album.id] = score to album
            if (albums.size > 8) {
                val lowest = albums.values.minOf { it.first }
                albums.remove(albums.entries.last { it.value.first == lowest }.key)
            }
        }

        suspend fun canExplore(): Boolean {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (discoveryTimeNanos() - deadline < 0) return true
            trace("search DISCOVERY_LIMIT provider=${streamExt.id}")
            count("search ${streamExt.id} discovery limit")
            return false
        }

        fun rankedMatches(tracks: List<Track>, phase: String): List<Track> {
            val reasons = mutableMapOf<String, Int>()
            val accepted = tracks.filterIndexed { index, candidate ->
                val reason = matchRejection(candidate, metaTrack, allowTitleVariant = !streamExt.id.equals("soundcloud", true)) { difference ->
                    trace("search ISRC_TITLE provider=${streamExt.id} phase=$phase candidate=${index + 1} $difference")
                } ?: return@filterIndexed true
                count("matching rejected $reason")
                reasons[reason] = (reasons[reason] ?: 0) + 1
                if (reasons[reason] == 1) {
                    val code = when {
                        candidate.isrc.isNullOrBlank() || metaTrack.isrc.isNullOrBlank() -> "missing"
                        sameIsrc(candidate, metaTrack) -> "same"
                        else -> "differentOrInvalid"
                    }
                    trace("search REJECT provider=${streamExt.id} phase=$phase candidate=${index + 1} reason=$reason isrc=$code")
                }
                false
            }
            if (reasons.isNotEmpty()) trace("search REJECTIONS provider=${streamExt.id} phase=$phase counts=$reasons")
            return accepted.sortedByDescending { sameIsrc(it, metaTrack) }
        }

        suspend fun direct(queryIndex: Int): Track? {
            val query = queries[queryIndex]
            note("Query ${queryIndex + 1}/${queries.size}: $query")
            trace("search QUERY provider=${streamExt.id} index=${queryIndex + 1}/${queries.size}")
            val feed = diagnose("Search feed") { searchClient.loadSearchFeed(query) }
            if (feed == null) {
                note("Search feed unavailable")
                return null
            }
            note("Search feed received")
            val tabs = (listOf(null) + feed.notSortTabs).distinct().filter {
                it?.id?.uppercase(Locale.ROOT) !in setOf("PLAYLIST", "PLAYLISTS", "ARTIST", "ARTISTS", "EPISODE", "EPISODES", "SHOW", "SHOWS", "PODCAST", "PODCASTS")
            }
            val orderedTabs = if (streamExt.id == "Youtube_music") tabs.sortedBy { tab ->
                when (tab?.id?.uppercase(Locale.ROOT)) {
                    "SONG", "SONGS", "TRACK", "TRACKS" -> 0
                    null -> 1
                    "ALL" -> 2
                    "VIDEO", "VIDEOS" -> 3
                    else -> 4
                }
            } else tabs
            note("Search tabs: total=${tabs.size}, notSort=${feed.notSortTabs.size}, regular=${feed.tabs.size}")


            // Prefer direct track matches before attempting album-based resolution.
            for (tab in orderedTabs) {
                if (!canExplore()) return null
                note("Opening tab: ${tab?.toString()?.take(100) ?: "default"}")
                val paged = diagnose("Open tab ${tab?.id ?: "default"}") { feed.getPagedData(tab).pagedData }
                if (paged == null) {
                    note("Unable to open tab")
                    continue
                }
                var cursor: String? = null
                val visitedCursors = mutableSetOf<String>()
                for (pageNumber in 0 until 3) {
                    if (!canExplore()) return null
                    val page = diagnose("Load page ${pageNumber + 1} of ${tab?.id ?: "default"}") { paged.loadPage(cursor) }
                    if (page == null) {
                        note("Unable to load page ${pageNumber + 1}")
                        break
                    }
                    note("Page ${pageNumber + 1}: shelves=${page.data.size}, types=" +
                        page.data.groupingBy { it.javaClass.simpleName }.eachCount().entries
                            .joinToString(",") { "${it.key}:${it.value}" }.take(240))

                    val media = page.data.flatMap { shelf ->
                        when (shelf) {
                            is Shelf.Item -> listOf(shelf.media)
                            is Shelf.Lists.Tracks -> shelf.list
                            is Shelf.Lists.Items -> shelf.list
                            else -> emptyList()
                        }
                    }
                    media.filterIsInstance<Album>().forEach { album ->
                        collectAlbum(album)
                    }
                    if (diagnostics != null) {
                        note("Media types: " + media.groupingBy { it.javaClass.simpleName }
                            .eachCount().entries.joinToString(",") { "${it.key}:${it.value}" }.take(180))
                    }
                    val candidates = media.filterIsInstance<Track>().filter { candidate ->
                        val fingerprint = listOf(candidate.id, candidate.title, candidate.artists.map { it.name }, candidate.duration, candidate.isrc).toString()
                        checkedCandidates.add(fingerprint).also { if (!it) count("search duplicate candidates") }
                    }
                    val matchedCandidates = rankedMatches(candidates, "query${queryIndex + 1}/${tab?.id ?: "default"}")
                    trace("search CANDIDATES provider=${streamExt.id} tab=${tab?.id ?: "default"} count=${candidates.size} matched=${matchedCandidates.size}")
                    for (candidate in matchedCandidates) {
                        if (!seenTracks.add(candidate.id)) continue
                        val loaded = diagnose("Load candidate track") { trackClient.loadTrack(candidate, isDownload) }
                        trace("search CANDIDATE_LOADED provider=${streamExt.id} servers=${loaded?.servers?.size ?: 0}")
                        note("Loaded ${candidate.title}: servers=${loaded?.servers?.size ?: 0}, streamables=${loaded?.streamables?.size ?: 0}")
                        if (loaded != null && loaded.servers.isNotEmpty()) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            if (loaded.id == candidate.id) onMatch(candidate)
                            else count("search cache identity changed")
                            return wrapStreams(loaded, metaTrack, streamExt.id, streamExt.name)
                        }
                    }
                    val next = page.continuation ?: break
                    if (!visitedCursors.add(next)) break
                    cursor = next
                }
            }
            return null
        }

        val seenAlbums = mutableSetOf<String>()
        suspend fun fallback(minimum: Int, limit: Int): Track? {
            val albumClient = streamExt.clientOrNull<AlbumClient>() ?: return null
            val ranked = albums.values.sortedByDescending { it.first }
            for ((score, album) in ranked) {
                if (score < minimum || seenAlbums.size >= limit) break
                if (!seenAlbums.add(album.id)) continue
                if (!canExplore()) return null
                trace("search ALBUM provider=${streamExt.id} rank=$score attempt=${seenAlbums.size}")
                note("Opening album: ${album.title.take(90)}")
                val loadedAlbum = diagnose("Load album") { albumClient.loadAlbum(album) }
                if (loadedAlbum == null) {
                    note("Unable to load album")
                    continue
                }
                val trackFeed = diagnose("Load album tracks") { albumClient.loadTracks(loadedAlbum) }
                if (trackFeed == null) {
                    note("Album tracks unavailable")
                    continue
                }
                val albumTabs = (listOf(null) + trackFeed.notSortTabs).distinct()
                for (tab in albumTabs) {
                    val paged = diagnose("Open album track tab") { trackFeed.getPagedData(tab).pagedData } ?: continue
                    var cursor: String? = null
                    val visitedCursors = mutableSetOf<String>()
                    for (pageNumber in 0 until 3) {
                        if (!canExplore()) return null
                        val page = diagnose("Load album track page") { paged.loadPage(cursor) } ?: break
                        val matches = rankedMatches(page.data, "album")
                        note("Album page ${pageNumber + 1}: tracks=${page.data.size}, matched=${matches.size}")
                        for (candidate in matches) {
                            if (!seenTracks.add(candidate.id)) continue
                            val loaded = diagnose("Load album candidate track") { trackClient.loadTrack(candidate, isDownload) }
                            note("Album track ${candidate.title}: servers=${loaded?.servers?.size ?: 0}, streamables=${loaded?.streamables?.size ?: 0}")
                            if (loaded != null && loaded.servers.isNotEmpty()) {
                                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                if (loaded.id == candidate.id) onMatch(candidate)
                                else count("search cache identity changed")
                                return wrapStreams(loaded, metaTrack, streamExt.id, streamExt.name)
                            }
                        }
                        val next = page.continuation ?: break
                        if (!visitedCursors.add(next)) break
                        cursor = next
                    }
                }
            }
            return null
        }

        // Try title + artist and title alone before spending time on album pages.
        for (index in queries.indices) {
            if (!canExplore()) return@tryProvider null
            direct(index)?.let { return@tryProvider it }
            if (index == 1) fallback(minimum = 3, limit = 1)?.let { return@tryProvider it }
        }
        fallback(minimum = 0, limit = 8)?.let { return@tryProvider it }
        note("No playable match found after ${queries.size} search strategies")
        null
    }

    private fun sameIsrc(candidate: Track, wanted: Track): Boolean {
        fun code(value: String?) = value.orEmpty().replace("-", "").trim().uppercase(Locale.ROOT)
        val expected = code(wanted.isrc)
        return expected.matches(Regex("[A-Z]{2}[A-Z0-9]{3}[0-9]{7}")) && expected == code(candidate.isrc)
    }

    private fun matches(candidate: Track, wanted: Track, provider: String): Boolean =
        matchRejection(candidate, wanted, allowTitleVariant = !provider.equals("soundcloud", true)) == null

    // Split explicit collaboration separators before normalization, never substrings.
    private val collaborationSeparator = Regex("\\s+(?:feat\\.?|ft\\.?|with|x)\\s+|\\s*[&,]\\s*", RegexOption.IGNORE_CASE)

    private fun collaborationParts(name: String): Set<String> =
        collaborationSeparator.split(name).map { normalize(it) }.filter { it.isNotEmpty() }.toSet()

    private val creditSuffix = Regex("""\s+(?:feat|featuring|ft|prod by|produced by) .+$""")
    private val protectedEdition = Regex("""\b(?:mix|edit|radio|extended|dub|demo|cover|clean|explicit|version|vip|rework|original|mono|stereo|reprise|deluxe|session)\b""")

    private fun titleCore(title: String) = title.replace(creditSuffix, "").replace(" ", "")

    private fun matchRejection(candidate: Track, wanted: Track, allowTitleVariant: Boolean = true, report: ((String) -> Unit)? = null): String? {
        val artists = wanted.artists.map { normalize(it.name) }.filter { it.isNotEmpty() }.toSet()
        var title = cleanTitle(candidate.title)
        val isFile = AUDIO_EXTENSION.containsMatchIn(candidate.title)
        val fileArtist = if (isFile) normalize(title.substringAfterLast(" - ", "")) else ""
        val candidateArtists = candidate.artists.map { normalize(it.name) }.toSet()
        val artistMatches = candidateArtists.any { it in artists } ||
            (candidate.artists.isEmpty() && fileArtist in artists)
        val wantedGroups = wanted.artists.map { collaborationParts(it.name) }
        val candidateGroups = candidate.artists.map { collaborationParts(it.name) }
        val wantedParts = wantedGroups.flatten().toSet()
        val candidateParts = candidateGroups.flatten().toSet()
        // Require a complete group to be covered, not just one fragment of a band name.
        val collaborationMatches = wantedParts.isNotEmpty() && candidateParts.isNotEmpty() &&
            (wantedGroups.any { it.size > 1 && candidateParts.containsAll(it) } ||
                candidateGroups.any { it.size > 1 && wantedParts.containsAll(it) })
        if (artists.isNotEmpty() && !artistMatches && !collaborationMatches && !sameIsrc(candidate, wanted)) return "artist"
        if (isFile && fileArtist in artists) title = title.substringBeforeLast(" - ")
        if (versionMarkers(candidate.title) != versionMarkers(wanted.title)) return "version"
        val wantedTitle = normalize(cleanTitle(wanted.title))
        val actualTitle = normalize(title)
        val expected = wanted.duration
        val actual = candidate.duration
        if (wantedTitle.isEmpty()) return "title"
        if (actualTitle != wantedTitle) {
            if (!allowTitleVariant || !sameIsrc(candidate, wanted)) return "title"
            val delta = if (actual != null && expected != null && actual > 0 && expected > 0)
                kotlin.math.abs(actual - expected) else null
            val reason = when {
                versionMarkers(candidate.title).isNotEmpty() ||
                    protectedEdition.containsMatchIn(normalize(candidate.title)) ||
                    protectedEdition.containsMatchIn(normalize(wanted.title)) -> "version"
                !artistMatches && !collaborationMatches -> "artist"
                delta == null || delta > 3000L -> "duration"
                titleCore(wantedTitle).length < 4 || titleCore(wantedTitle) != titleCore(actualTitle) -> "title"
                else -> null
            }
            report?.invoke("wantedLength=${wantedTitle.length} actualLength=${actualTitle.length} " +
                "commonPrefix=${wantedTitle.commonPrefixWith(actualTitle).length} deltaMs=$delta result=${reason ?: "accepted"}")
            return reason
        }
        if (expected != null && actual != null && expected > 0 && actual > 0 && !sameIsrc(candidate, wanted)) {
            if (kotlin.math.abs(expected - actual) > maxOf(15000L, expected / 10)) return "duration"
        }
        return null
    }

    private val versionPattern = Regex("""\b(?:remix|live|acoustic|instrumental|slowed|sped\s+up|speed\s+up|nightcore|karaoke|remaster(?:ed)?)\b""")
    private fun versionMarkers(title: String): Set<String> =
        versionPattern.findAll(normalize(title)).map { it.value }.toSet()

    private val officialBracketSuffix = Regex("""\s*[\[(]\s*(?:official audio|official music video|official video|lyric video|lyrics|audio)\s*[\])]\s*$""", RegexOption.IGNORE_CASE)
    private val officialPlainSuffix = Regex("""\s+[-–—]\s+(?:official audio|official music video|official video|lyric video|lyrics|audio)\s*$""", RegexOption.IGNORE_CASE)
    private val productionSuffix = Regex("""\s+[-–—]\s+prod(?:uced)?\.?\s+by\s+.+$""", RegexOption.IGNORE_CASE)
    private val combiningMarks = Regex("\\p{M}+")
    private val apostrophes = Regex("['’]")
    private val wordSeparators = Regex("[^\\p{L}\\p{N}]+")

    private fun cleanTitle(title: String): String = title
        .replace(AUDIO_EXTENSION, "")
        .replace(FEATURE_BRACKETS, "")
        .replace(officialBracketSuffix, "")
        .replace(officialPlainSuffix, "")
        .replace(productionSuffix) { match ->
            if (versionMarkers(match.value).isEmpty()) "" else match.value
        }
        .replace(FEATURE_SUFFIX, "")
        .trim()

    private fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKD)
        .lowercase(Locale.ROOT)
        .replace(combiningMarks, "")
        .replace(apostrophes, "")
        .replace(wordSeparators, " ")
        .trim()

    private suspend fun <T> tryProvider(block: suspend () -> T): T? = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        generateSequence(error as Throwable?) { it.cause }.take(8)
            .filterIsInstance<CancellationException>().firstOrNull()?.let { throw it }
        count("provider operation errors")
        trace("provider operation ERROR type=${error.javaClass.simpleName}")
        null
    }

    override suspend fun loadAlbum(album: Album): Album = getMetadataExtension().client<AlbumClient>().loadAlbum(album)
    override suspend fun loadTracks(album: Album): Feed<Track>? = getMetadataExtension().client<AlbumClient>().loadTracks(album)
    override suspend fun loadFeed(album: Album): Feed<Shelf>? = getMetadataExtension().client<AlbumClient>().loadFeed(album)
    override suspend fun loadArtist(artist: Artist): Artist = getMetadataExtension().client<ArtistClient>().loadArtist(artist)
    override suspend fun loadFeed(artist: Artist): Feed<Shelf> = getMetadataExtension().client<ArtistClient>().loadFeed(artist)
    override suspend fun loadPlaylist(playlist: Playlist): Playlist = getMetadataExtension().client<PlaylistClient>().loadPlaylist(playlist)
    override suspend fun loadTracks(playlist: Playlist): Feed<Track> = getMetadataExtension().client<PlaylistClient>().loadTracks(playlist)
    override suspend fun loadFeed(playlist: Playlist): Feed<Shelf>? = getMetadataExtension().client<PlaylistClient>().loadFeed(playlist)
    override suspend fun listEditablePlaylists(track: Track?): List<Pair<Playlist, Boolean>> = getMetadataExtension().clientOrNull<PlaylistEditClient>()?.listEditablePlaylists(track) ?: emptyList()
    override suspend fun createPlaylist(title: String, description: String?): Playlist = getMetadataExtension().clientOrNull<PlaylistEditClient>()?.createPlaylist(title, description) ?: throw Exception(Localization.text("Not supported"))
    override suspend fun addTracksToPlaylist(playlist: Playlist, tracks: List<Track>, index: Int, new: List<Track>) = getMetadataExtension().clientOrNull<PlaylistEditClient>()?.addTracksToPlaylist(playlist, tracks, index, new) ?: throw Exception(Localization.text("Not supported"))
    override suspend fun removeTracksFromPlaylist(playlist: Playlist, tracks: List<Track>, indexes: List<Int>) = getMetadataExtension().clientOrNull<PlaylistEditClient>()?.removeTracksFromPlaylist(playlist, tracks, indexes) ?: throw Exception(Localization.text("Not supported"))
    override suspend fun moveTrackInPlaylist(playlist: Playlist, tracks: List<Track>, fromIndex: Int, toIndex: Int) = getMetadataExtension().clientOrNull<PlaylistEditClient>()?.moveTrackInPlaylist(playlist, tracks, fromIndex, toIndex) ?: throw Exception(Localization.text("Not supported"))
    override suspend fun editPlaylistMetadata(playlist: Playlist, title: String, description: String?) = getMetadataExtension().clientOrNull<PlaylistEditClient>()?.editPlaylistMetadata(playlist, title, description) ?: throw Exception(Localization.text("Not supported"))
    override suspend fun deletePlaylist(playlist: Playlist) = getMetadataExtension().clientOrNull<PlaylistEditClient>()?.deletePlaylist(playlist) ?: throw Exception(Localization.text("Not supported"))
    override suspend fun isItemSaved(item: EchoMediaItem): Boolean = getMetadataExtension().clientOrNull<SaveClient>()?.isItemSaved(item) ?: false
    override suspend fun saveToLibrary(item: EchoMediaItem, shouldSave: Boolean) = getMetadataExtension().clientOrNull<SaveClient>()?.saveToLibrary(item, shouldSave) ?: throw Exception(Localization.text("Not supported"))
    override suspend fun isItemLiked(item: EchoMediaItem): Boolean = getMetadataExtension().clientOrNull<LikeClient>()?.isItemLiked(item) ?: false
    override suspend fun likeItem(item: EchoMediaItem, shouldLike: Boolean) = getMetadataExtension().clientOrNull<LikeClient>()?.likeItem(item, shouldLike) ?: throw Exception(Localization.text("Not supported"))
    override suspend fun onShare(item: EchoMediaItem): String = getMetadataExtension().clientOrNull<ShareClient>()?.onShare(item) ?: throw Exception(Localization.text("Not supported"))
    override suspend fun isFollowing(item: EchoMediaItem): Boolean = getMetadataExtension().clientOrNull<FollowClient>()?.isFollowing(item) ?: false
    override suspend fun followItem(item: EchoMediaItem, shouldFollow: Boolean) = getMetadataExtension().clientOrNull<FollowClient>()?.followItem(item, shouldFollow) ?: throw Exception(Localization.text("Not supported"))
    override suspend fun getFollowersCount(item: EchoMediaItem): Long? = getMetadataExtension().clientOrNull<FollowClient>()?.getFollowersCount(item)
    override suspend fun isItemHidden(item: EchoMediaItem): Boolean = getMetadataExtension().clientOrNull<HideClient>()?.isItemHidden(item) ?: false
    override suspend fun hideItem(item: EchoMediaItem, shouldHide: Boolean) = getMetadataExtension().clientOrNull<HideClient>()?.hideItem(item, shouldHide) ?: throw Exception(Localization.text("Not supported"))
    override suspend fun radio(item: EchoMediaItem, context: EchoMediaItem?): Radio = getMetadataExtension().clientOrNull<RadioClient>()?.radio(item, context) ?: throw Exception(Localization.text("Not supported"))
    override suspend fun loadRadio(radio: Radio): Radio = getMetadataExtension().clientOrNull<RadioClient>()?.loadRadio(radio) ?: throw Exception(Localization.text("Not supported"))
    override suspend fun loadTracks(radio: Radio): Feed<Track> = getMetadataExtension().clientOrNull<RadioClient>()?.loadTracks(radio) ?: throw Exception(Localization.text("Not supported"))
}
