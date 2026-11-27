package com.amethyst_music

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.viewModelScope
import com.amethyst_music.data.AlbumSummary
import com.amethyst_music.data.ArtistSummary
import com.amethyst_music.data.ArtistUtils
import com.amethyst_music.data.LyricsCache
import com.amethyst_music.data.OfflineLibrary
import com.amethyst_music.data.PersistentCookieJar
import com.amethyst_music.data.Playlist
import com.amethyst_music.data.PurpleClient
import com.amethyst_music.data.PurpleException
import com.amethyst_music.data.SearchText
import com.amethyst_music.data.ServerPreferences
import com.amethyst_music.data.SessionPersistence
import com.amethyst_music.data.Track
import com.amethyst_music.data.TrackDownloader
import com.amethyst_music.data.UserAffinity
import com.amethyst_music.player.MusicPlayer
import com.amethyst_music.player.PlaybackController
import com.amethyst_music.player.QueueGenerator
import com.amethyst_music.ui.theme.AlbumArtColorExtractor
import com.amethyst_music.util.DownloadNotificationManager
import com.amethyst_music.util.NetworkObserver
import com.amethyst_music.util.NetworkStatus
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import com.amethyst_music.player.PlaybackHolder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

enum class AppScreen {
    Setup,
    Login,
    Main,
}

/** The full-screen pages that slide up over the tabs and can be open several at once — e.g. an
 * album page, then an artist page opened from the full player on top of it. */
enum class OverlayPage {
    History,
    Artist,
    Album,
    Playlist,
}

private data class DownloadNotifState(
    val active: Boolean,
    val total: Int,
    val completed: Int,
    val progressPercent: Int,
)

enum class SortOrder {
    POPULARITY,
    TITLE_ASC,
    ARTIST_ASC,
    DATE_UPLOAD_DESC,
    DATE_UPLOAD_ASC
}

/** Which kind of result the search shows — the filter chips under the search bar. */
enum class SearchScope {
    ALL,
    /** Songs matched on their title only. */
    SONGS,
    ARTISTS,
    ALBUMS,
    PLAYLISTS,
}

private data class SearchRequest(val query: String, val scope: SearchScope)

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = ServerPreferences(application)
    private val sessionPersistence = SessionPersistence(application)
    private val offlineLibrary = OfflineLibrary(application)
    private val trackDownloader = TrackDownloader()
    private val downloadNotificationManager = DownloadNotificationManager(application)
    private val lyricsCache = LyricsCache(application)
    private val networkObserver = NetworkObserver(application)
    private var cookieJar: PersistentCookieJar? = null
    private var client: PurpleClient? = null
    val musicPlayer = MusicPlayer(application)

    private val _screen = MutableStateFlow(
        when {
            !prefs.hasServer -> AppScreen.Setup
            else -> AppScreen.Login
        },
    )
    val screen: StateFlow<AppScreen> = _screen.asStateFlow()

    private val _offlineOnlyMode = MutableStateFlow(false)
    val offlineOnlyMode: StateFlow<Boolean> = _offlineOnlyMode.asStateFlow()

    private val _isOnline = MutableStateFlow(true)
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val _isCheckingConnection = MutableStateFlow(false)
    val isCheckingConnection: StateFlow<Boolean> = _isCheckingConnection.asStateFlow()

    private val _isAppInForeground = MutableStateFlow(false)
    val isAppInForeground: StateFlow<Boolean> = _isAppInForeground.asStateFlow()

    private val _showNetworkMessage = Channel<String>(Channel.CONFLATED)
    val networkMessages = _showNetworkMessage.receiveAsFlow()

    private val _showOfflineConfirmation = MutableStateFlow(false)
    val showOfflineConfirmation: StateFlow<Boolean> = _showOfflineConfirmation.asStateFlow()

    private var hasDeclinedOfflineThisSession = false

    private val _serverUrl = MutableStateFlow(prefs.serverUrl.orEmpty())
    val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()

    private val _siteName = MutableStateFlow("Amethyst Music")
    val siteName: StateFlow<String> = _siteName.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _tracks = MutableStateFlow<List<Track>>(emptyList())
    val tracks: StateFlow<List<Track>> = _tracks.asStateFlow()

    private val _offlineTracks = MutableStateFlow<List<Track>>(emptyList())
    val offlineTracks: StateFlow<List<Track>> = _offlineTracks.asStateFlow()

    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = _playlists.asStateFlow()

    private val _genres = MutableStateFlow<List<String>>(emptyList())

    /** All genres the server knows about — used by the admin metadata editor, which has to be
     * able to tag a track with a genre the user personally ignores. */
    val allGenres: StateFlow<List<String>> = _genres.asStateFlow()

    private val _homeRecommended = MutableStateFlow<List<Track>>(emptyList())
    val homeRecommendedTracks: StateFlow<List<Track>> = _homeRecommended.asStateFlow()

    private val _homePopular = MutableStateFlow<List<Track>>(emptyList())
    val homePopularTracks: StateFlow<List<Track>> = _homePopular.asStateFlow()

    private val _homeHiddenGems = MutableStateFlow<List<Track>>(emptyList())
    val homeHiddenGems: StateFlow<List<Track>> = _homeHiddenGems.asStateFlow()

    // Caller's real listen history (action=history) — populated on login/loadLibrary and
    // whenever the History page is opened, so it reflects plays made earlier in the session.
    private val _listenHistory = MutableStateFlow<List<Track>>(emptyList())
    val listenHistory: StateFlow<List<Track>> = _listenHistory.asStateFlow()

    private val _showHistory = MutableStateFlow(false)
    val showHistory: StateFlow<Boolean> = _showHistory.asStateFlow()

    private val _selectedGenres = MutableStateFlow<Set<String>>(emptySet())
    val selectedGenres: StateFlow<Set<String>> = _selectedGenres.asStateFlow()

    /**
     * Genres the user has switched off in Settings. Everything that *suggests* or *lists* music
     * — Home's rows, the Library/Offline lists, search results and the generated-queue pool —
     * skips these, so an ignored genre stops turning up on its own. Deliberately not applied to
     * places the user navigated to on purpose (an album, artist or playlist page, the current
     * queue): hiding tracks there would look like missing data rather than a filter.
     */
    private val _ignoredGenres = MutableStateFlow(prefs.ignoredGenres)
    val ignoredGenres: StateFlow<Set<String>> = _ignoredGenres.asStateFlow()

    private fun List<Track>.withoutIgnoredGenres(ignored: Set<String> = _ignoredGenres.value): List<Track> =
        if (ignored.isEmpty()) this else filterNot { ignored.contains(it.genre) }

    /** The genres offered by the Library's genre filter — ignored ones are left out, since a
     * filter chip for a genre whose tracks are all hidden would only ever select nothing. */
    val genres: StateFlow<List<String>> = combine(_genres, _ignoredGenres) { all, ignored ->
        if (ignored.isEmpty()) all else all.filterNot { ignored.contains(it) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /**
     * The genres offered by the Settings ignore list: the server's admin-managed list plus any
     * genre the loaded tracks actually carry. The union matters because the two can disagree —
     * an untagged track falls back to [Track.UNTAGGED_GENRE] and a genre dropped from the
     * server's table leaves its old tracks behind — and a genre with no chip would be one the
     * user can see but can't switch off.
     */
    val ignorableGenres: StateFlow<List<String>> = combine(
        _genres, _tracks, _offlineTracks
    ) { serverGenres, tracks, offline ->
        val used = (tracks.asSequence() + offline.asSequence()).map { it.genre }
        (serverGenres.asSequence() + used)
            .filter { it.isNotBlank() }
            .distinct()
            .sortedBy { it.lowercase() }
            .toList()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _sortOrder = MutableStateFlow(SortOrder.POPULARITY)
    val sortOrder: StateFlow<SortOrder> = _sortOrder.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchScope = MutableStateFlow(SearchScope.ALL)
    val searchScope: StateFlow<SearchScope> = _searchScope.asStateFlow()

    // Query + scope travel together, both to keep the filter combines under kotlinx's five-flow
    // typed limit and because every search result list needs both.
    private val searchRequest = combine(_searchQuery, _searchScope) { q, scope ->
        SearchRequest(SearchText.prepareQuery(q), scope)
    }

    // Offline has no playlists to search, so the Playlists chip isn't offered there — and if it
    // was picked on another tab, Offline falls back to showing everything rather than nothing.
    private val offlineSearchRequest = searchRequest.map {
        if (it.scope == SearchScope.PLAYLISTS) it.copy(scope = SearchScope.ALL) else it
    }

    /** Applies the search to a track list. Songs only show up under All (matched on title,
     * artist or genre) and Songs (title only); the other scopes are about artist/album/playlist
     * results, so they yield no songs while a search is active. */
    private fun List<Track>.matchingSearch(request: SearchRequest): List<Track> {
        val q = request.query
        if (q.isEmpty()) return this
        return when (request.scope) {
            SearchScope.ALL -> filter {
                SearchText.matches(it.title, q) ||
                    SearchText.matches(it.artist, q) ||
                    SearchText.matches(it.genre, q)
            }
            SearchScope.SONGS -> filter { SearchText.matches(it.title, q) }
            SearchScope.ARTISTS, SearchScope.ALBUMS, SearchScope.PLAYLISTS -> emptyList()
        }
    }

    val filteredTracks: StateFlow<List<Track>> = combine(
        _tracks, searchRequest, _selectedGenres, _sortOrder, _ignoredGenres
    ) { tracks, request, genres, sort, ignored ->
        var filtered = tracks.withoutIgnoredGenres(ignored).matchingSearch(request)
        if (genres.isNotEmpty()) {
            filtered = filtered.filter { genres.contains(it.genre) }
        }
        when (sort) {
            SortOrder.POPULARITY -> filtered.sortedByDescending { it.playCount }
            SortOrder.TITLE_ASC -> filtered.sortedBy { it.title.lowercase() }
            SortOrder.ARTIST_ASC -> filtered.sortedBy { it.artist.lowercase() }
            SortOrder.DATE_UPLOAD_DESC -> filtered.sortedByDescending { it.id }
            SortOrder.DATE_UPLOAD_ASC -> filtered.sortedBy { it.id }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val filteredOfflineTracks: StateFlow<List<Track>> = combine(
        _offlineTracks, offlineSearchRequest, _selectedGenres, _sortOrder, _ignoredGenres
    ) { tracks, request, genres, sort, ignored ->
        var filtered = tracks.withoutIgnoredGenres(ignored).matchingSearch(request)
        if (genres.isNotEmpty()) {
            filtered = filtered.filter { genres.contains(it.genre) }
        }
        when (sort) {
            SortOrder.POPULARITY -> filtered.sortedByDescending { it.playCount }
            SortOrder.TITLE_ASC -> filtered.sortedBy { it.title.lowercase() }
            SortOrder.ARTIST_ASC -> filtered.sortedBy { it.artist.lowercase() }
            SortOrder.DATE_UPLOAD_DESC -> filtered.sortedByDescending { it.id }
            SortOrder.DATE_UPLOAD_ASC -> filtered.sortedBy { it.id }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Groups tracks that share [Track.album] and match the current search query, for the
     * "album" result card shown above search results — mirrors how artist matches surface via
     * per-row tappable names, but albums have no per-track precedent so they get their own row. */
    private fun matchingAlbums(tracks: List<Track>, request: SearchRequest): List<AlbumSummary> {
        val q = request.query
        if (q.isEmpty() || request.scope !in setOf(SearchScope.ALL, SearchScope.ALBUMS)) return emptyList()
        return tracks
            .filter { !it.album.isNullOrBlank() }
            .groupBy { it.album!! }
            .filterKeys { SearchText.matches(it, q) }
            .map { (name, ts) -> AlbumSummary(name, ts.size, ts.maxBy { it.id }) }
            .sortedBy { it.name.lowercase() }
    }

    val filteredAlbums: StateFlow<List<AlbumSummary>> = combine(
        _tracks, searchRequest, _ignoredGenres
    ) { tracks, request, ignored -> matchingAlbums(tracks.withoutIgnoredGenres(ignored), request) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val filteredOfflineAlbums: StateFlow<List<AlbumSummary>> = combine(
        _offlineTracks, offlineSearchRequest, _ignoredGenres
    ) { tracks, request, ignored -> matchingAlbums(tracks.withoutIgnoredGenres(ignored), request) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Groups tracks by individual (split) artist name matching the current search query, for
     * the "artist" result card shown above search results — mirrors [matchingAlbums].
     *
     * Grouped case-insensitively so name-casing variants across tracks (e.g. "s3rl" on one
     * upload, "S3RL" on another) collapse into a single result instead of two — matching the
     * case-insensitive comparison [ArtistUtils.trackBelongsToArtist] already uses when opening
     * an artist page. The casing used by the most tracks wins as the display name, so one
     * inconsistently-tagged track doesn't override how the artist is usually styled. */
    private fun matchingArtists(tracks: List<Track>, request: SearchRequest): List<ArtistSummary> {
        val q = request.query
        if (q.isEmpty() || request.scope !in setOf(SearchScope.ALL, SearchScope.ARTISTS)) return emptyList()
        val lang = currentLangCode()
        val tracksByKey = LinkedHashMap<String, MutableList<Track>>()
        val nameCountsByKey = HashMap<String, MutableMap<String, Int>>()
        tracks.forEach { track ->
            ArtistUtils.splitArtistNames(ArtistUtils.fixEntities(track.artist, lang)).forEach { name ->
                val key = name.lowercase()
                tracksByKey.getOrPut(key) { mutableListOf() }.add(track)
                val counts = nameCountsByKey.getOrPut(key) { mutableMapOf() }
                counts[name] = (counts[name] ?: 0) + 1
            }
        }
        return tracksByKey
            .filterKeys { SearchText.matches(it, q) }
            .map { (key, ts) ->
                val displayName = nameCountsByKey.getValue(key).maxBy { it.value }.key
                ArtistSummary(displayName, ts.size, ts.maxBy { it.id })
            }
            .sortedBy { it.name.lowercase() }
    }

    val filteredArtists: StateFlow<List<ArtistSummary>> = combine(
        _tracks, searchRequest, _ignoredGenres
    ) { tracks, request, ignored -> matchingArtists(tracks.withoutIgnoredGenres(ignored), request) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val filteredOfflineArtists: StateFlow<List<ArtistSummary>> = combine(
        _offlineTracks, offlineSearchRequest, _ignoredGenres
    ) { tracks, request, ignored -> matchingArtists(tracks.withoutIgnoredGenres(ignored), request) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Playlists whose name or creator matches the search, for the "Playlists" result section —
     * like albums/artists, only populated while searching (and only under All or Playlists). */
    val filteredPlaylists: StateFlow<List<Playlist>> = combine(_playlists, searchRequest) { playlists, request ->
        val q = request.query
        if (q.isEmpty() || request.scope !in setOf(SearchScope.ALL, SearchScope.PLAYLISTS)) {
            emptyList()
        } else {
            playlists.filter { SearchText.matches(it.name, q) || SearchText.matches(it.creatorName, q) }
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _selectedTab = MutableStateFlow(0)
    val selectedTab: StateFlow<Int> = _selectedTab.asStateFlow()

    private val _recentGenres = MutableStateFlow(prefs.recentGenrePlays)
    
    /** Sets Popular/Hidden Gems locally. Recommended is handled separately by
     * [refreshRecommended] so it's written to exactly once per load — see that function for why. */
    private fun refreshHomeSections() {
        // Bail on a cold start (nothing loaded yet) rather than writing empty rows, but do let
        // an ignore-everything filter genuinely empty them.
        if (_tracks.value.isEmpty()) return
        val allTracks = _tracks.value.withoutIgnoredGenres()

        _homePopular.value = allTracks.sortedByDescending { it.playCount }.take(10)

        // Hidden Gems: least listened songs (including 0 views) with random rotation
        // Take a pool of the top 30 lowest viewed tracks, then shuffle and take 10
        _homeHiddenGems.value = allTracks.sortedBy { it.playCount }.take(30).shuffled().take(10)
    }

    /** Local genre-recency guess for Recommended — the fallback used when the server call in
     * [refreshRecommended] fails (offline, older server) or returns nothing. */
    private fun localRecommendedGuess(tracks: List<Track>): List<Track> {
        val allTracks = tracks.withoutIgnoredGenres()
        if (allTracks.isEmpty()) return emptyList()
        val recent = _recentGenres.value.filterKeys { !_ignoredGenres.value.contains(it) }
        if (recent.isEmpty()) return allTracks.shuffled().take(10)

        val topGenres = recent.entries.sortedByDescending { it.value }.take(3).map { it.key }.toSet()
        val recommended = allTracks.filter { topGenres.contains(it.genre) }.shuffled().take(10)
        return if (recommended.size < 5) {
            (recommended + allTracks.filter { !topGenres.contains(it.genre) }.shuffled().take(10 - recommended.size)).distinct()
        } else {
            recommended
        }
    }

    /** Sets [_homeRecommended] exactly once per load: tries api.php's own action=recommend
     * ranking (listen_history + playlist affinity, weighted by recency, with a
     * popularity/randomness fallback server-side for users with no signal yet) — mirrors how
     * index.php feeds its "Recommended for you" carousel — and only falls back to the local
     * genre-recency guess if that request fails or the app is offline. Deliberately *not* split
     * into "show the local guess immediately, then swap in the server result" — that flashed a
     * visibly different (and shuffled-per-call, so different again on every refresh) row before
     * the real one loaded.
     *
     * loadLibrary() can be triggered more than once in quick succession (the Home pull-to-refresh
     * and the toolbar refresh button both call it, and several other actions do too) — without
     * cancelling the previous attempt, two overlapping calls race their network requests and
     * whichever happens to *finish* last wins, regardless of which was *started* last. On a slow
     * or flaky connection the older call's request can easily resolve after the newer one's,
     * silently reverting a correct result back to the local random/genre guess — this is exactly
     * what showed up as "random recommendation, then the real one" on real networks even though
     * it was invisible on a fast local dev connection. Cancelling the in-flight job before
     * starting a new one guarantees only the most recent call can ever write the result. */
    private fun refreshRecommended() {
        val purple = client
        recommendedJob?.cancel()
        recommendedJob = viewModelScope.launch {
            val recommended = if (purple != null && !_offlineOnlyMode.value) {
                try {
                    withContext(Dispatchers.IO) { purple.fetchRecommendations(15) }
                        .withoutIgnoredGenres()
                        .ifEmpty { null }
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            if (recommended != null) {
                _homeRecommended.value = recommended
            } else {
                // Read _tracks.value lazily rather than upfront: this now runs concurrently with
                // the tracks fetch (see loadLibrary()), so on a cold start tracks may still be
                // empty the instant this call is made but ready by the time the fallback is
                // actually needed. If it's still empty here too, leave _homeRecommended as-is
                // rather than replacing any previous good data with an empty guess.
                val allTracks = _tracks.value
                if (allTracks.isNotEmpty()) _homeRecommended.value = localRecommendedGuess(allTracks)
            }
        }
    }

    /** Refreshes [_listenHistory] from action=history. Requires a logged-in user — anonymous
     * calls fail server-side, so this just leaves the history empty rather than erroring.
     * Cancels any in-flight fetch first — same overlapping-loadLibrary()-calls race as
     * [refreshRecommended]. */
    private fun fetchListenHistory() {
        val purple = client ?: return
        if (_offlineOnlyMode.value) return
        listenHistoryJob?.cancel()
        listenHistoryJob = viewModelScope.launch {
            try {
                _listenHistory.value = withContext(Dispatchers.IO) { purple.fetchHistory(100) }
            } catch (_: Exception) {
                _listenHistory.value = emptyList()
            }
        }
    }

    fun openHistory() {
        _showHistory.value = true
        bringToFront(OverlayPage.History)
        fetchListenHistory()
    }

    fun closeHistory() {
        _showHistory.value = false
    }

    /** Plays a track from the History page, queuing the rest of the listened history. */
    fun playHistoryTrack(track: Track) {
        playFromQueue(_listenHistory.value, track)
    }

    /** "Play All" / "Play Random" on the History page. */
    fun playAllHistoryTracks(shuffled: Boolean) {
        val list = _listenHistory.value
        if (list.isEmpty()) return
        val ordered = if (shuffled) list.shuffled() else list
        playFromQueue(ordered, ordered.first())
    }

    private val _language = MutableStateFlow(prefs.language)
    val language: StateFlow<String> = _language.asStateFlow()

    private val _backgroundColor = MutableStateFlow(prefs.backgroundColor)
    val backgroundColor: StateFlow<Long> = _backgroundColor.asStateFlow()

    private val _useHarmony = MutableStateFlow(prefs.useHarmony)
    val useHarmony: StateFlow<Boolean> = _useHarmony.asStateFlow()

    private val _dynamicThemeEnabled = MutableStateFlow(prefs.dynamicThemeEnabled)
    val dynamicThemeEnabled: StateFlow<Boolean> = _dynamicThemeEnabled.asStateFlow()

    private val _dynamicThemeFullPlayerOnly = MutableStateFlow(prefs.dynamicThemeFullPlayerOnly)
    val dynamicThemeFullPlayerOnly: StateFlow<Boolean> = _dynamicThemeFullPlayerOnly.asStateFlow()

    private val _dynamicFallbackColor = MutableStateFlow(prefs.dynamicFallbackColor)
    val dynamicFallbackColor: StateFlow<Long> = _dynamicFallbackColor.asStateFlow()

    private val _dynamicFallbackHarmony = MutableStateFlow(prefs.dynamicFallbackHarmony)
    val dynamicFallbackHarmony: StateFlow<Boolean> = _dynamicFallbackHarmony.asStateFlow()

    // Color extracted from the current track's album art via Palette, for the "Dynamic" theme.
    private val _dynamicAlbumColor = MutableStateFlow<Long?>(null)
    val dynamicAlbumColor: StateFlow<Long?> = _dynamicAlbumColor.asStateFlow()

    private val _dynamicAccentColor = MutableStateFlow<Long?>(null)
    val dynamicAccentColor: StateFlow<Long?> = _dynamicAccentColor.asStateFlow()

    private val _isAdmin = MutableStateFlow(prefs.isAdmin)
    val isAdmin: StateFlow<Boolean> = _isAdmin.asStateFlow()

    private val _adminModeEnabled = MutableStateFlow(prefs.adminModeEnabled)
    val adminModeEnabled: StateFlow<Boolean> = _adminModeEnabled.asStateFlow()

    private val _artistLinksEnabled = MutableStateFlow(prefs.artistLinksEnabled)
    val artistLinksEnabled: StateFlow<Boolean> = _artistLinksEnabled.asStateFlow()

    private val _artistLinksInListsEnabled = MutableStateFlow(prefs.artistLinksInListsEnabled)
    val artistLinksInListsEnabled: StateFlow<Boolean> = _artistLinksInListsEnabled.asStateFlow()

    private val _defaultPlaybackSpeed = MutableStateFlow(prefs.defaultPlaybackSpeed)
    val defaultPlaybackSpeed: StateFlow<Float> = _defaultPlaybackSpeed.asStateFlow()

    private val _showFullPlayer = MutableStateFlow(false)
    val showFullPlayer: StateFlow<Boolean> = _showFullPlayer.asStateFlow()

    private val _downloadedIds = MutableStateFlow<Set<Int>>(emptySet())
    val downloadedIds: StateFlow<Set<Int>> = _downloadedIds.asStateFlow()

    private val _downloadingIds = MutableStateFlow<Set<Int>>(emptySet())
    val downloadingIds: StateFlow<Set<Int>> = _downloadingIds.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Map<Int, Float>>(emptyMap())
    val downloadProgress: StateFlow<Map<Int, Float>> = _downloadProgress.asStateFlow()

    private val _isBulkDownloading = MutableStateFlow(false)
    val isBulkDownloading: StateFlow<Boolean> = _isBulkDownloading.asStateFlow()

    private val _isBulkDownloadPaused = MutableStateFlow(false)
    val isBulkDownloadPaused: StateFlow<Boolean> = _isBulkDownloadPaused.asStateFlow()

    private var bulkDownloadJob: Job? = null

    // Set while a bulk download is being torn down via cancelBulkDownload(), so the
    // in-flight download's forced IOException isn't reported to the user as a real failure.
    @Volatile private var isCancellingBulkDownload = false

    // Tracks progress through the current run of downloads, for the download notification.
    // Both reset to 0 once downloadingIds drains back to empty.
    private val _downloadQueueTotal = MutableStateFlow(0)
    private val _downloadQueueCompleted = MutableStateFlow(0)

    private val _lyrics = MutableStateFlow<String?>(null)
    val lyrics: StateFlow<String?> = _lyrics.asStateFlow()

    // Cache for cover URLs to avoid repeated logic and blocking I/O
    private val coverUrlCache = ConcurrentHashMap<Pair<Int, Boolean>, String?>()

    data class LyricLine(val timeMs: Long, val text: String)
    private val _parsedLyrics = MutableStateFlow<List<LyricLine>>(emptyList())
    val parsedLyrics: StateFlow<List<LyricLine>> = _parsedLyrics.asStateFlow()

    private val _isLoadingLyrics = MutableStateFlow(false)
    val isLoadingLyrics: StateFlow<Boolean> = _isLoadingLyrics.asStateFlow()

    private val _showLyrics = MutableStateFlow(false)
    val showLyrics: StateFlow<Boolean> = _showLyrics.asStateFlow()

    private val _showEqualizer = MutableStateFlow(false)
    val showEqualizer: StateFlow<Boolean> = _showEqualizer.asStateFlow()

    private val _showBulkDownload = MutableStateFlow(false)
    val showBulkDownload: StateFlow<Boolean> = _showBulkDownload.asStateFlow()

    // When each overlay page was last opened. These pages are siblings in one Box, so without
    // this they'd paint in declaration order — an artist page opened from the full player while
    // an album page was up would land *behind* the album, since the album is declared later.
    // Stamps are kept after a page closes so it keeps its place while its exit animation runs.
    private var pageOpenCounter = 0L
    private val pageOpenedAt = MutableStateFlow<Map<OverlayPage, Long>>(emptyMap())

    /** Overlay pages ordered bottom → top by when they were last opened. Unopened pages tie at
     * 0 and keep [OverlayPage]'s declaration order, which matches the old fixed layering. */
    val pageStackOrder: StateFlow<List<OverlayPage>> = pageOpenedAt
        .map { stamps -> OverlayPage.entries.sortedBy { stamps[it] ?: 0L } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, OverlayPage.entries.toList())

    private val _selectedArtist = MutableStateFlow<String?>(null)
    val selectedArtist: StateFlow<String?> = _selectedArtist.asStateFlow()

    val artistTracks: StateFlow<List<Track>> = combine(
        _selectedArtist, _tracks, _offlineTracks, _offlineOnlyMode
    ) { name, tracks, offline, offlineMode ->
        if (name == null) return@combine emptyList()
        val source = if (offlineMode) offline else tracks
        source.filter { ArtistUtils.trackBelongsToArtist(it.artist, name, currentLangCode()) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _selectedAlbum = MutableStateFlow<String?>(null)
    val selectedAlbum: StateFlow<String?> = _selectedAlbum.asStateFlow()

    val albumTracks: StateFlow<List<Track>> = combine(
        _selectedAlbum, _tracks, _offlineTracks, _offlineOnlyMode
    ) { name, tracks, offline, offlineMode ->
        if (name == null) return@combine emptyList()
        val source = if (offlineMode) offline else tracks
        source.filter { it.album == name }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _trackToAddToPlaylist = MutableStateFlow<Track?>(null)
    val trackToAddToPlaylist: StateFlow<Track?> = _trackToAddToPlaylist.asStateFlow()

    private val _currentPlaylist = MutableStateFlow<Playlist?>(null)
    val currentPlaylist: StateFlow<Playlist?> = _currentPlaylist.asStateFlow()

    private val _currentPlaylistTracks = MutableStateFlow<List<Track>>(emptyList())
    val currentPlaylistTracks: StateFlow<List<Track>> = _currentPlaylistTracks.asStateFlow()

    private val _playlistEditMode = MutableStateFlow(false)
    val playlistEditMode: StateFlow<Boolean> = _playlistEditMode.asStateFlow()

    private val _showAddSongsToPlaylist = MutableStateFlow(false)
    val showAddSongsToPlaylist: StateFlow<Boolean> = _showAddSongsToPlaylist.asStateFlow()

    private var searchJob: Job? = null
    private var progressJob: Job? = null
    private var recommendedJob: Job? = null
    private var listenHistoryJob: Job? = null

    // Taste profile (action=user_affinity) feeding the generated-queue engine's scoring —
    // fetched once per session (on login / session restore) and kept in memory rather than
    // re-fetched before every batch. Empty for an anonymous or brand-new user, which the
    // generator treats as "no personal bonus" rather than an error.
    @Volatile
    private var userAffinity: UserAffinity = UserAffinity.EMPTY

    private fun refreshUserAffinity() {
        val purple = client ?: run { userAffinity = UserAffinity.EMPTY; return }
        viewModelScope.launch(Dispatchers.IO) {
            userAffinity = try { purple.fetchUserAffinity() } catch (_: Exception) { UserAffinity.EMPTY }
        }
    }

    /** Client-side "DJ continuation" generator handed to [MusicPlayer.playGenerated] — pure
     * local computation over whatever tracks the app already has loaded. */
    private val generatorProvider: suspend (Track, Set<Int>, List<String>, Int) -> List<Track> =
        { seed, exclude, recentArtists, batchSize ->
            val fullPool = if (_offlineOnlyMode.value) _offlineTracks.value else _tracks.value
            // Fall back to the unfiltered pool if ignoring genres leaves nothing to continue
            // with — an empty batch ends playback, which is worse than honouring the setting.
            val pool = fullPool.withoutIgnoredGenres().ifEmpty { fullPool }
            QueueGenerator.generateBatch(seed, pool, exclude, userAffinity, recentArtists, batchSize)
        }

    val hasOfflineLibrary: Boolean
        get() = offlineLibrary.hasTracksForServer(prefs.serverUrl)

    init {
        // Only override the per-app locale if the user explicitly picked one in Settings;
        // otherwise leave it unset so the app (and keyboard) follow the system locale.
        if (prefs.language.isNotBlank()) {
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(prefs.language))
        }
        musicPlayer.setPlaybackSpeed(prefs.defaultPlaybackSpeed)
        prefs.serverUrl?.let { url ->
            initClient(url)
            tryRestoreSession()
        }
        refreshOfflineState()
        startProgressUpdates()
        updatePlayerCallbacks()
        observeTrackChanges()
        observeNetwork()
        observeDownloadNotifications()
    }

    private fun observeDownloadNotifications() {
        viewModelScope.launch {
            combine(
                _downloadingIds, _downloadProgress, _downloadQueueTotal, _downloadQueueCompleted,
            ) { downloading, progress, total, completed ->
                val avgPercent = if (progress.isNotEmpty()) {
                    (progress.values.average() * 100).toInt()
                } else {
                    0
                }
                DownloadNotifState(downloading.isNotEmpty(), total, completed, avgPercent)
            }.collectLatest { state ->
                if (!state.active) {
                    downloadNotificationManager.clear()
                } else {
                    downloadNotificationManager.update(
                        state.completed,
                        state.total.coerceAtLeast(1),
                        state.progressPercent,
                    )
                }
            }
        }
    }

    private fun observeNetwork() {
        viewModelScope.launch {
            networkObserver.status.collectLatest { status ->
                val online = status == NetworkStatus.Available
                _isOnline.value = online
                
                if (!online) {
                    delay(3000) // Debounce network drops
                    if (_screen.value == AppScreen.Main && !_offlineOnlyMode.value && !hasDeclinedOfflineThisSession) {
                        // Only show popup if app is in foreground OR music is playing.
                        // If music is paused and phone is locked (background), don't trigger.
                        if (_isAppInForeground.value || musicPlayer.isPlaying.value) {
                            _showOfflineConfirmation.value = true
                        }
                    }
                }
            }
        }
    }

    /** Manually re-checks connectivity on demand (Settings button, pull-to-refresh in Offline tab). */
    fun recheckConnection() {
        if (_isCheckingConnection.value) return
        viewModelScope.launch {
            _isCheckingConnection.value = true
            val online = withContext(Dispatchers.IO) {
                networkObserver.currentStatus() == NetworkStatus.Available
            }
            _isOnline.value = online
            _showNetworkMessage.trySend(
                if (online) getString(R.string.connection_restored) else getString(R.string.still_offline)
            )
            _isCheckingConnection.value = false
        }
    }

    fun setAppInForeground(foreground: Boolean) {
        _isAppInForeground.value = foreground
        if (foreground && !_isOnline.value && _screen.value == AppScreen.Main && !_offlineOnlyMode.value && !hasDeclinedOfflineThisSession) {
            _showOfflineConfirmation.value = true
        }
    }

    fun confirmOfflineMode() {
        _showOfflineConfirmation.value = false
        _offlineOnlyMode.value = true
        _selectedTab.value = 3 // Switch to Downloads
    }

    fun dismissOfflineConfirmation() {
        _showOfflineConfirmation.value = false
        hasDeclinedOfflineThisSession = true
    }

    private fun observeTrackChanges() {
        viewModelScope.launch {
            musicPlayer.currentTrack.collectLatest { track ->
                _lyrics.value = null
                if (_showLyrics.value && track != null) {
                    fetchLyrics(track)
                }
            }
        }
        viewModelScope.launch {
            musicPlayer.currentTrack.collectLatest { track ->
                val coverUrl = track?.let { coverUrlForTrack(it) }
                if (coverUrl != null) {
                    withContext(Dispatchers.IO) {
                        val bg = AlbumArtColorExtractor.extractBackgroundColor(getApplication<Application>(), okHttpClient(), coverUrl)
                        val accent = AlbumArtColorExtractor.extractAccentColor(getApplication<Application>(), okHttpClient(), coverUrl)
                        _dynamicAlbumColor.value = bg
                        _dynamicAccentColor.value = accent
                    }
                } else {
                    _dynamicAlbumColor.value = null
                    _dynamicAccentColor.value = null
                }
            }
        }
    }

    fun okHttpClient() = client?.okHttpClient

    private fun getString(resId: Int, vararg args: Any): String {
        return getApplication<Application>().getString(resId, *args)
    }

    private fun currentServerUrl(): String? = prefs.serverUrl

    /** UI language code for artist-name entity decoding, e.g. artist page matching. */
    private fun currentLangCode(): String =
        _language.value.ifBlank { java.util.Locale.getDefault().language }

    private fun updatePlayerCallbacks() {
        PlaybackHolder.controller = object : PlaybackController {
            override fun onSkipNext() = nextTrack()
            override fun onSkipPrevious() = previousTrack()
        }
        musicPlayer.setPlaybackCallbacks(
            streamUrl = { track, forceRemote -> playbackUrl(track, forceRemote) },
            onIncrementPlay = { id ->
                if (!_offlineOnlyMode.value) {
                    client?.let { purple ->
                        viewModelScope.launch(Dispatchers.IO) { purple.incrementPlay(id) }
                    }
                }
            },
            coverUrl = { track, forceRemote -> coverUrlForTrack(track, forceRemote) },
        )
    }

    private fun initClient(url: String) {
        val normalized = ServerPreferences.normalizeServerUrl(url)
        cookieJar = PersistentCookieJar(normalized, sessionPersistence)
        client = PurpleClient(normalized, cookieJar).apply {
            setCredentials(prefs.savedUsername, sessionPersistence.savedPassword)
        }
        musicPlayer.setOkHttpClient(client?.okHttpClient)
    }

    private fun tryRestoreSession() {
        val purple = client ?: return
        val serverUrl = currentServerUrl() ?: return
        viewModelScope.launch {
            _isLoading.value = true
            try {
                var isAdminResult = prefs.isAdmin
                val restored = withContext(Dispatchers.IO) {
                    val user = prefs.savedUsername
                    val pass = sessionPersistence.savedPassword
                    
                    // If we have saved credentials, call login to get fresh is_admin status
                    if (!user.isNullOrBlank() && !pass.isNullOrBlank()) {
                        isAdminResult = purple.login(user, pass)
                        return@withContext true
                    }
                    
                    // Otherwise try to use existing cookies
                    purple.hasValidSession()
                }
                
                if (restored) {
                    client?.setCredentials(prefs.savedUsername, sessionPersistence.savedPassword)
                    prefs.isAdmin = isAdminResult
                    _isAdmin.value = isAdminResult
                    _adminModeEnabled.value = prefs.adminModeEnabled
                    _offlineOnlyMode.value = false
                    loadLibrary()
                    refreshUserAffinity()
                    _screen.value = AppScreen.Main
                }
            } catch (_: Exception) {
                purple.clearSession()
            } finally {
                _isLoading.value = false
            }
        }
    }

    private fun persistLogin(username: String, password: String) {
        prefs.savedUsername = username
        sessionPersistence.saveCredentials(username, password)
    }

    private fun refreshOfflineState() {
        val server = currentServerUrl() ?: return
        offlineLibrary.reload()
        _offlineTracks.value = offlineLibrary.getTracks(server)
        _downloadedIds.value = offlineLibrary.getDownloadedIds(server).toSet()
    }

    fun playbackUrl(track: Track, forceRemote: Boolean = false): String {
        val server = currentServerUrl()
        if (server != null && !forceRemote) {
            offlineLibrary.getMusicUri(server, track.id)?.let { return it.toString() }
        }
        return client?.musicUrl(track.id) ?: ""
    }

    fun coverUrlForTrack(track: Track, forceRemote: Boolean = false): String? {
        val key = track.id to forceRemote
        coverUrlCache[key]?.let { return it }

        val server = currentServerUrl()
        val url = if (server != null && !forceRemote) {
            offlineLibrary.getCoverUri(server, track.id)?.toString()
                ?: client?.coverUrl(track.id)
        } else {
            client?.coverUrl(track.id)
        }
        
        if (url != null) coverUrlCache[key] = url
        return url
    }

    fun isDownloaded(trackId: Int): Boolean = _downloadedIds.value.contains(trackId)

    fun isDownloading(trackId: Int): Boolean = _downloadingIds.value.contains(trackId)

    fun clearError() {
        _error.value = null
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
        // The filter chips only show while searching, so a cleared search starts the next one
        // back on All instead of silently keeping a filter the user can no longer see.
        if (query.isBlank()) _searchScope.value = SearchScope.ALL
    }

    fun setSearchScope(scope: SearchScope) {
        _searchScope.value = scope
    }

    fun toggleGenre(genre: String) {
        _selectedGenres.update { current ->
            if (current.contains(genre)) current - genre
            else current + genre
        }
    }

    fun clearGenreFilters() {
        _selectedGenres.value = emptySet()
    }

    fun setSortOrder(order: SortOrder) {
        _sortOrder.value = order
    }

    fun setSelectedTab(tab: Int) {
        _selectedTab.value = tab
    }

    fun setLanguage(lang: String) {
        prefs.language = lang
        _language.value = lang
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(lang))
    }

    fun setBackgroundColor(color: Long) {
        prefs.backgroundColor = color
        _backgroundColor.value = color
    }

    fun setUseHarmony(enabled: Boolean) {
        prefs.useHarmony = enabled
        _useHarmony.value = enabled
    }

    fun setDynamicThemeEnabled(enabled: Boolean) {
        prefs.dynamicThemeEnabled = enabled
        _dynamicThemeEnabled.value = enabled
    }

    fun setDynamicThemeFullPlayerOnly(enabled: Boolean) {
        prefs.dynamicThemeFullPlayerOnly = enabled
        _dynamicThemeFullPlayerOnly.value = enabled
    }

    fun setDynamicFallbackTheme(color: Long, harmony: Boolean) {
        prefs.dynamicFallbackColor = color
        prefs.dynamicFallbackHarmony = harmony
        _dynamicFallbackColor.value = color
        _dynamicFallbackHarmony.value = harmony
    }

    fun setAdminModeEnabled(enabled: Boolean) {
        prefs.adminModeEnabled = enabled
        _adminModeEnabled.value = enabled
    }

    fun setArtistLinksEnabled(enabled: Boolean) {
        prefs.artistLinksEnabled = enabled
        _artistLinksEnabled.value = enabled
    }

    fun setArtistLinksInListsEnabled(enabled: Boolean) {
        prefs.artistLinksInListsEnabled = enabled
        _artistLinksInListsEnabled.value = enabled
    }

    /** Switches one genre on/off in the ignore list (see [ignoredGenres]). The Library and
     * search lists re-filter themselves, but Home's rows are snapshots taken at load time, so
     * they're rebuilt here — otherwise a just-ignored genre would sit on Home until the next
     * refresh, and un-ignoring one wouldn't bring its tracks back at all. */
    fun setGenreIgnored(genre: String, ignored: Boolean) {
        val updated = _ignoredGenres.value.toMutableSet().apply {
            if (ignored) add(genre) else remove(genre)
        }
        if (updated == _ignoredGenres.value) return
        prefs.ignoredGenres = updated
        _ignoredGenres.value = updated
        // A genre that's now ignored must not stay active in the Library's genre filter — its
        // chip is gone from the dropdown, so the user would have no way to clear it.
        if (ignored) {
            _selectedGenres.value = _selectedGenres.value - genre
        }
        refreshHomeSections()
        refreshRecommended()
    }

    /** Clears the whole ignore list in one tap. */
    fun clearIgnoredGenres() {
        if (_ignoredGenres.value.isEmpty()) return
        prefs.ignoredGenres = emptySet()
        _ignoredGenres.value = emptySet()
        refreshHomeSections()
        refreshRecommended()
    }

    /** Sets the default playback speed applied at the start of every future session. */
    fun setDefaultPlaybackSpeed(speed: Float) {
        prefs.defaultPlaybackSpeed = speed
        _defaultPlaybackSpeed.value = speed
    }

    fun refreshCache() {
        lyricsCache.clear()
        coverUrlCache.clear()
        loadLibrary(refreshOfflineMetadata = true)
    }

    fun openFullPlayer() {
        _showFullPlayer.value = true
    }

    fun closeFullPlayer() {
        _showFullPlayer.value = false
        _showLyrics.value = false
    }

    fun openEqualizer() {
        _showEqualizer.value = true
    }

    fun closeEqualizer() {
        _showEqualizer.value = false
    }

    fun openBulkDownload() {
        _showBulkDownload.value = true
    }

    fun closeBulkDownload() {
        _showBulkDownload.value = false
    }

    private fun bringToFront(page: OverlayPage) {
        pageOpenedAt.update { it + (page to ++pageOpenCounter) }
    }

    /** Closes every overlay page at once — for the bottom tab bar, where tapping a tab should
     * land on that tab rather than on whichever page was stacked underneath the current one. */
    fun closeAllPages() {
        closeHistory()
        closeArtistPage()
        closeAlbumPage()
        closePlaylist()
    }

    fun openArtistPage(name: String) {
        _selectedArtist.value = name
        bringToFront(OverlayPage.Artist)
    }

    fun closeArtistPage() {
        _selectedArtist.value = null
    }

    fun openAlbumPage(name: String) {
        _selectedAlbum.value = name
        bringToFront(OverlayPage.Album)
    }

    fun closeAlbumPage() {
        _selectedAlbum.value = null
    }

    fun showAddToPlaylist(track: Track) {
        _trackToAddToPlaylist.value = track
    }

    fun hideAddToPlaylist() {
        _trackToAddToPlaylist.value = null
    }

    fun toggleLyrics() {
        val newState = !_showLyrics.value
        _showLyrics.value = newState
        if (newState) {
            musicPlayer.currentTrack.value?.let { fetchLyrics(it) }
        }
    }

    private fun fetchLyrics(track: Track) {
        // Check cache first
        lyricsCache.get(track.id)?.let { cached ->
            _lyrics.value = cached
            _parsedLyrics.value = parseLrc(cached)
            _isLoadingLyrics.value = false
            return
        }

        viewModelScope.launch {
            _isLoadingLyrics.value = true
            _lyrics.value = null
            try {
                // lrclib matches against a single artist and doesn't want "&"/"&amp;"/"and"
                // joiners — searching with the raw "Artist1 & Artist2" string routinely misses,
                // so query with just the primary (first-split) artist name instead.
                val lyricsArtist = ArtistUtils.splitArtistNames(track.artist).firstOrNull() ?: track.artist
                val url = "https://lrclib.net/api/get".toHttpUrl().newBuilder()
                    .addQueryParameter("artist_name", lyricsArtist)
                    .addQueryParameter("track_name", track.title)
                    .build()

                val request = Request.Builder()
                    .header("User-Agent", "AmethystMusic/1.0")
                    .url(url)
                    .build()
                val okHttpClient = client?.okHttpClient ?: OkHttpClient()

                withContext(Dispatchers.IO) {
                    okHttpClient.newCall(request).execute().use { response ->
                        if (response.isSuccessful) {
                            val body = response.body?.string()
                            if (body != null) {
                                val json = JSONObject(body)
                                // org.json's optString() returns the literal string "null" (not
                                // blank) for a key whose value is JSON null — lrclib does this
                                // for syncedLyrics/plainLyrics on plenty of tracks (instrumentals,
                                // or ones missing one of the two), so guard with isNull() first
                                // or the app ends up displaying the word "null" as the lyrics.
                                fun stringOrBlank(key: String) = if (json.isNull(key)) "" else json.optString(key)
                                val lrc = stringOrBlank("syncedLyrics").ifBlank { stringOrBlank("plainLyrics") }
                                val result = lrc.ifBlank { getString(R.string.no_lyrics) }
                                if (lrc.isNotBlank()) {
                                    lyricsCache.put(track.id, lrc)
                                }
                                _lyrics.value = result
                                _parsedLyrics.value = parseLrc(lrc)
                            }
                        } else if (response.code == 404) {
                            _lyrics.value = getString(R.string.no_lyrics)
                            _parsedLyrics.value = emptyList()
                        } else {
                            _lyrics.value = getString(R.string.error_lyrics)
                            _parsedLyrics.value = emptyList()
                        }
                    }
                }
            } catch (e: Exception) {
                _lyrics.value = getString(R.string.error_lyrics)
                _parsedLyrics.value = emptyList()
            } finally {
                _isLoadingLyrics.value = false
            }
        }
    }

    private fun parseLrc(lrc: String): List<LyricLine> {
        val lines = mutableListOf<LyricLine>()
        val regex = Regex("\\[(\\d{2}):(\\d{2})\\.(\\d{2,3})](.*)")
        lrc.split("\n").forEach { line ->
            val match = regex.find(line)
            if (match != null) {
                val min = match.groupValues[1].toLong()
                val sec = match.groupValues[2].toLong()
                val ms = match.groupValues[3].toLong().let { if (it < 100) it * 10 else it }
                val timeMs = (min * 60 + sec) * 1000 + ms
                val text = match.groupValues[4].trim()
                lines.add(LyricLine(timeMs, text))
            }
        }
        return lines.sortedBy { it.timeMs }
    }

    fun saveServer(url: String, onSuccess: () -> Unit = {}) {
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                val normalized = ServerPreferences.normalizeServerUrl(url)
                prefs.serverUrl = normalized
                _serverUrl.value = normalized
                initClient(normalized)
                val purple = client!!
                val name = withContext(Dispatchers.IO) { purple.validateServer() }
                _siteName.value = name
                musicPlayer.setOkHttpClient(purple.okHttpClient)
                refreshOfflineState()
                updatePlayerCallbacks()
                _screen.value = AppScreen.Login
                onSuccess()
            } catch (e: PurpleException) {
                _error.value = e.message
            } catch (e: Exception) {
                _error.value = getString(
                    R.string.error_connection_failed,
                    e.message ?: getString(R.string.error_network)
                )
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun login(username: String, password: String) {
        val purple = client ?: run {
            _error.value = getString(R.string.error_no_server)
            return
        }
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                val isAdmin = withContext(Dispatchers.IO) {
                    purple.login(username.trim(), password)
                }
                purple.setCredentials(username.trim(), password)
                prefs.isAdmin = isAdmin
                _isAdmin.value = isAdmin
                persistLogin(username.trim(), password)
                _offlineOnlyMode.value = false
                loadLibrary()
                refreshUserAffinity()
                _screen.value = AppScreen.Main
            } catch (e: PurpleException) {
                _error.value = e.message
            } catch (e: Exception) {
                _error.value = getString(
                    R.string.error_connection_failed,
                    e.message ?: getString(R.string.error_network)
                )
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun register(username: String, password: String) {
        val purple = client ?: return
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                val isAdmin = withContext(Dispatchers.IO) {
                    purple.register(username.trim(), password)
                    purple.login(username.trim(), password)
                }
                purple.setCredentials(username.trim(), password)
                prefs.isAdmin = isAdmin
                _isAdmin.value = isAdmin
                persistLogin(username.trim(), password)
                _offlineOnlyMode.value = false
                loadLibrary()
                _screen.value = AppScreen.Main
            } catch (e: PurpleException) {
                _error.value = e.message
            } catch (e: Exception) {
                _error.value = e.message ?: getString(R.string.create_account_error)
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun openOfflineLibrary() {
        val server = currentServerUrl() ?: run {
            _error.value = getString(R.string.error_no_server)
            return
        }
        if (!offlineLibrary.hasTracksForServer(server)) {
            _error.value = getString(R.string.error_no_offline)
            return
        }
        _offlineOnlyMode.value = true
        refreshOfflineState()
        _selectedTab.value = 2
        _screen.value = AppScreen.Main
    }

    fun loadLibrary(refreshOfflineMetadata: Boolean = false) {
        if (_offlineOnlyMode.value) {
            refreshOfflineState()
            return
        }
        val purple = client ?: return
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                // Kick off every independent network call up front instead of waiting for
                // tracks to fully resolve before even starting playlists/genres/recommend/
                // history — none of those need the track list to make their own request, so
                // the old sequencing (tracks, *then* start the rest) added each one's full
                // round-trip on top of the tracks fetch instead of overlapping it. These launch
                // calls don't suspend, so by the time the tracks fetch below actually hits the
                // network, all of these are already in flight alongside it.
                launch {
                    try {
                        val playlists = withContext(Dispatchers.IO) { purple.fetchPlaylists() }
                        _playlists.value = playlists
                    } catch (_: Exception) {}
                }
                launch {
                    try {
                        val fetchedGenres = withContext(Dispatchers.IO) { purple.fetchGenres() }
                        _genres.value = fetchedGenres
                    } catch (_: Exception) {}
                }
                refreshRecommended()
                fetchListenHistory()

                val trackList = withContext(Dispatchers.IO) {
                    purple.fetchTracks()
                }
                _tracks.value = trackList

                if (refreshOfflineMetadata) {
                    refreshDownloadedMetadata(trackList)
                }
                refreshHomeSections()
                refreshOfflineState()
            } catch (e: Exception) {
                _error.value = e.message ?: getString(R.string.error_load_failed)
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun downloadTrack(track: Track) {
        val purple = client ?: run {
            _error.value = getString(R.string.error_login_required_download)
            return
        }
        if (isDownloaded(track.id) || isDownloading(track.id)) return
        viewModelScope.launch { downloadTrackInternal(track, purple) }
    }

    fun downloadAllTracks() {
        val purple = client ?: run {
            _error.value = getString(R.string.error_login_required_download)
            return
        }
        if (_isBulkDownloading.value) return
        // "Download all" means the library the user actually browses, so ignored genres are
        // left on the server rather than filling the device with music they've hidden.
        val toDownload = _tracks.value
            .withoutIgnoredGenres()
            .filter { !isDownloaded(it.id) && !isDownloading(it.id) }
        if (toDownload.isEmpty()) return
        runBulkDownload(toDownload, purple)
    }

    fun refreshAllDownloads() {
        val purple = client ?: run {
            _error.value = getString(R.string.error_login_required_download)
            return
        }
        if (_isBulkDownloading.value) return
        val server = currentServerUrl() ?: return
        // Re-fetch the files using the already-cached metadata, so info shown for
        // downloaded tracks doesn't change here — only "Refresh Cache" in Settings does that.
        val tracksToRefresh = offlineLibrary.getTracks(server)
        if (tracksToRefresh.isEmpty()) return
        runBulkDownload(tracksToRefresh, purple, skipIfDownloaded = false)
    }

    private fun runBulkDownload(toDownload: List<Track>, purple: PurpleClient, skipIfDownloaded: Boolean = true) {
        _isBulkDownloadPaused.value = false
        bulkDownloadJob = viewModelScope.launch {
            _isBulkDownloading.value = true
            try {
                for (track in toDownload) {
                    while (_isBulkDownloadPaused.value && isActive) {
                        delay(300)
                    }
                    if (!isActive) break
                    val shouldSkip = isDownloading(track.id) || (skipIfDownloaded && isDownloaded(track.id))
                    if (!shouldSkip) {
                        downloadTrackInternal(track, purple)
                    }
                }
            } finally {
                isCancellingBulkDownload = false
                _isBulkDownloading.value = false
                _isBulkDownloadPaused.value = false
            }
        }
    }

    /** Toggles pausing the bulk download queue after the current track finishes. */
    fun toggleBulkDownloadPause() {
        if (!_isBulkDownloading.value) return
        _isBulkDownloadPaused.update { !it }
    }

    /**
     * Force-stops a stuck or unwanted bulk download without requiring an app restart:
     * cancels the queue, interrupts whichever file is downloading right now, and resets
     * all download-related state back to idle.
     */
    fun cancelBulkDownload() {
        if (!_isBulkDownloading.value && bulkDownloadJob == null) return
        isCancellingBulkDownload = true
        trackDownloader.cancelCurrent()
        bulkDownloadJob?.cancel()
        bulkDownloadJob = null
        _isBulkDownloading.value = false
        _isBulkDownloadPaused.value = false
        _downloadingIds.value = emptySet()
        _downloadProgress.value = emptyMap()
        _downloadQueueTotal.value = 0
        _downloadQueueCompleted.value = 0
        downloadNotificationManager.clear()
    }

    private suspend fun downloadTrackInternal(track: Track, purple: PurpleClient) {
        val server = currentServerUrl() ?: return
        _downloadingIds.update { it + track.id }
        _downloadProgress.update { it + (track.id to 0f) }
        _downloadQueueTotal.update { it + 1 }
        try {
            withContext(Dispatchers.IO) {
                trackDownloader.download(
                    httpClient = purple.okHttpClient,
                    purple = purple,
                    track = track,
                    serverUrl = server,
                    library = offlineLibrary,
                    onProgress = { progress ->
                        // TrackDownloader already throttles callbacks to ~every 200ms,
                        // so every update here is safe to forward directly.
                        viewModelScope.launch(Dispatchers.Main) {
                            _downloadProgress.update { it + (track.id to progress) }
                        }
                    },
                )
            }
            refreshOfflineState()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: PurpleException) {
            if (!isCancellingBulkDownload) _error.value = e.message
        } catch (e: Exception) {
            if (!isCancellingBulkDownload) _error.value = getString(R.string.error_download_failed, e.message ?: "")
        } finally {
            _downloadingIds.update { it - track.id }
            _downloadProgress.update { it - track.id }
            _downloadQueueCompleted.update { it + 1 }
            if (_downloadingIds.value.isEmpty()) {
                _downloadQueueTotal.value = 0
                _downloadQueueCompleted.value = 0
            }
        }
    }

    private suspend fun refreshDownloadedMetadata(freshTracks: List<Track>) {
        val server = currentServerUrl() ?: return
        val purple = client ?: return
        val downloadedIds = offlineLibrary.getDownloadedIds(server).toSet()
        if (downloadedIds.isEmpty()) return
        val tracksToRefresh = freshTracks.filter { downloadedIds.contains(it.id) }
        if (tracksToRefresh.isEmpty()) return

        withContext(Dispatchers.IO) {
            tracksToRefresh.forEach { track ->
                try {
                    val coverFile = offlineLibrary.coverFileFor(track.id, track.cover)
                    trackDownloader.downloadCover(purple.okHttpClient, purple.coverUrl(track.id), coverFile)
                    val coverRelPath = if (coverFile.exists() && coverFile.length() > 0) {
                        "covers/${track.id}.${track.cover.substringAfterLast('.', "png")}"
                    } else {
                        null
                    }
                    offlineLibrary.updateTrackMetadata(server, track, coverRelPath)
                } catch (_: Exception) {
                    offlineLibrary.updateTrackMetadata(server, track)
                }
            }
        }
    }

    fun uploadTrack(
        title: String,
        artist: String,
        genre: String,
        album: String,
        musicBytes: ByteArray,
        musicName: String,
        coverBytes: ByteArray?,
        coverName: String?,
        onSuccess: () -> Unit = {}
    ) {
        val purple = client ?: return
        viewModelScope.launch {
            _isLoading.value = true
            _error.value = null
            try {
                withContext(Dispatchers.IO) {
                    purple.uploadTrack(
                        title = title,
                        artist = artist,
                        genre = genre,
                        album = album,
                        musicBytes = musicBytes,
                        musicName = musicName,
                        coverBytes = coverBytes,
                        coverName = coverName
                    )
                }
                loadLibrary()
                onSuccess()
            } catch (e: Exception) {
                _error.value = e.message ?: "Upload failed"
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun removeDownload(track: Track) {
        val server = currentServerUrl() ?: return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                offlineLibrary.remove(server, track.id)
            }
            refreshOfflineState()
        }
    }

    fun logout() {
        client?.clearSession()
        client?.setCredentials(null, null)
        prefs.isAdmin = false
        prefs.adminModeEnabled = false
        _isAdmin.value = false
        _adminModeEnabled.value = false
        sessionPersistence.clearCredentials()
        sessionPersistence.clearAllForServer(currentServerUrl())
        lyricsCache.clear()
        coverUrlCache.clear()
        musicPlayer.stop()
        _tracks.value = emptyList()
        _playlists.value = emptyList()
        _listenHistory.value = emptyList()
        _showHistory.value = false
        _offlineOnlyMode.value = false
        userAffinity = UserAffinity.EMPTY
        _screen.value = AppScreen.Login
    }

    fun changeServer() {
        client?.clearSession()
        sessionPersistence.clearAllForServer(currentServerUrl())
        musicPlayer.stop()
        _offlineOnlyMode.value = false
        _screen.value = AppScreen.Setup
    }

    fun exitOfflineMode() {
        _offlineOnlyMode.value = false
        // Don't change screen, just load library if possible
        loadLibrary()
    }

    /** Plain library/offline browsing (no search text) queues exactly the currently visible
     * list, rotated so the tapped song is first — nothing generated or appended. Everything
     * else (a home carousel tap, or any search results) gets the generated treatment, seeded
     * on just the tapped song. */
    fun playTrack(track: Track) {
        val currentTab = _selectedTab.value
        val searching = _searchQuery.value.isNotBlank()
        val plainBrowsing = (currentTab == 1 || currentTab == 3) && !searching
        if (plainBrowsing) {
            val list = if (currentTab == 3) {
                filteredOfflineTracks.value.ifEmpty { offlineTracks.value }
            } else {
                filteredTracks.value.ifEmpty { tracks.value }
            }
            if (list.isEmpty()) return
            val idx = list.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
            playFromQueue(list.subList(idx, list.size) + list.subList(0, idx), track)
        } else {
            playGeneratedFrom(listOf(track), track)
        }
    }

    /** Plays a track from the currently open artist page: that artist's own tracks first (in
     * page order), then a generated continuation once they're exhausted, seeded on the last one. */
    fun playArtistTrack(track: Track) {
        playGeneratedFrom(artistTracks.value, track)
    }

    /** Plays a track from the currently open album page — same as [playArtistTrack] but for the
     * currently open album's own tracks. */
    fun playAlbumTrack(track: Track) {
        playGeneratedFrom(albumTracks.value, track)
    }

    /** "Play All" / "Play Random" on the artist page. */
    fun playAllArtistTracks(shuffled: Boolean) {
        val list = artistTracks.value
        if (list.isEmpty()) return
        val ordered = if (shuffled) list.shuffled() else list
        playGeneratedFrom(ordered, ordered.first())
    }

    /** "Play All" / "Play Random" on the album page — same as [playAllArtistTracks] but for
     * the currently open album's tracks. */
    fun playAllAlbumTracks(shuffled: Boolean) {
        val list = albumTracks.value
        if (list.isEmpty()) return
        val ordered = if (shuffled) list.shuffled() else list
        playGeneratedFrom(ordered, ordered.first())
    }

    /** Plays a track from the currently open playlist page, queuing exactly that playlist's
     * songs in playlist order — bounded, nothing is ever appended after the last one. */
    fun playPlaylistTrack(track: Track) {
        playFromQueue(_currentPlaylistTracks.value, track)
    }

    /** "Play All" / "Play Random" on the playlist page — same as [playPlaylistTrack] but for
     * the currently open playlist's tracks. */
    fun playAllPlaylistTracks(shuffled: Boolean) {
        val list = _currentPlaylistTracks.value
        if (list.isEmpty()) return
        val ordered = if (shuffled) list.shuffled() else list
        playFromQueue(ordered, ordered.first())
    }

    private fun recordPlay(track: Track) {
        prefs.recordGenrePlay(track.genre)
        _recentGenres.value = prefs.recentGenrePlays

        if (!_offlineOnlyMode.value) {
            client?.let { purple ->
                viewModelScope.launch(Dispatchers.IO) { purple.incrementPlay(track.id) }
            }
        }
    }

    /** Bounded queue: plain library/offline browsing and playlists — never grows. */
    private fun playFromQueue(baseQueue: List<Track>, track: Track) {
        if (baseQueue.isEmpty()) return
        val index = baseQueue.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        musicPlayer.playQueue(baseQueue, index) { t, fr -> playbackUrl(t, fr) }
        recordPlay(track)
    }

    /** Generated queue: [prefix] is the bounded content to play before the generated
     * continuation kicks in — just [track] itself for search/home taps, or an artist's/album's
     * own tracks (with [track] somewhere inside it) for those pages. */
    private fun playGeneratedFrom(prefix: List<Track>, track: Track) {
        if (prefix.isEmpty()) return
        val index = prefix.indexOfFirst { it.id == track.id }.coerceAtLeast(0)
        musicPlayer.playGenerated(prefix, index, { t, fr -> playbackUrl(t, fr) }, generatorProvider)
        recordPlay(track)
    }

    fun openPlaylist(playlist: Playlist) {
        _currentPlaylist.value = playlist
        bringToFront(OverlayPage.Playlist)
        _currentPlaylistTracks.value = emptyList()
        _playlistEditMode.value = false
        val purple = client ?: return
        viewModelScope.launch {
            _isLoading.value = true
            try {
                val tracks = withContext(Dispatchers.IO) {
                    purple.fetchPlaylistTracks(playlist.songIds)
                }
                _currentPlaylistTracks.value = tracks
            } catch (e: Exception) {
                _error.value = e.message
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun closePlaylist() {
        _currentPlaylist.value = null
        _currentPlaylistTracks.value = emptyList()
        _playlistEditMode.value = false
        _showAddSongsToPlaylist.value = false
    }

    fun togglePlaylistEditMode() {
        _playlistEditMode.value = !_playlistEditMode.value
    }

    fun openAddSongsToPlaylist() {
        _showAddSongsToPlaylist.value = true
    }

    fun hideAddSongsToPlaylist() {
        _showAddSongsToPlaylist.value = false
    }

    /** True for the playlist's own creator or an admin — the only users the server lets
     * rename/reorder/change visibility/delete it, mirroring api.php's own `playlist_mod` check. */
    fun canEditPlaylist(playlist: Playlist): Boolean {
        return _isAdmin.value || (playlist.creatorName.isNotBlank() && playlist.creatorName == prefs.savedUsername)
    }

    /** Keeps [_playlists] and, if it's the one currently open, [_currentPlaylist] in sync with a
     * server-confirmed change without a full [loadLibrary] round trip. */
    private fun updatePlaylistLocally(updated: Playlist) {
        _playlists.value = _playlists.value.map { if (it.id == updated.id) updated else it }
        if (_currentPlaylist.value?.id == updated.id) {
            _currentPlaylist.value = updated
        }
    }

    fun createPlaylist(name: String, isPublic: Boolean = true) {
        val purple = client ?: return
        viewModelScope.launch {
            _isLoading.value = true
            try {
                withContext(Dispatchers.IO) {
                    purple.createPlaylist(name, isPublic)
                }
                loadLibrary()
            } catch (e: Exception) {
                _error.value = e.message
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun renamePlaylist(playlist: Playlist, newName: String) {
        if (newName.isBlank() || newName == playlist.name) return
        val purple = client ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { purple.renamePlaylist(playlist.id, newName) }
                updatePlaylistLocally(playlist.copy(name = newName))
            } catch (e: Exception) {
                _error.value = e.message
            }
        }
    }

    fun setPlaylistVisibility(playlist: Playlist, isPublic: Boolean) {
        if (isPublic == playlist.isPublic) return
        val purple = client ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { purple.setPlaylistVisibility(playlist.id, isPublic) }
                updatePlaylistLocally(playlist.copy(isPublic = isPublic))
            } catch (e: Exception) {
                _error.value = e.message
            }
        }
    }

    /** Persists a drag-and-drop/▲▼ reorder. [newOrderIds] must already be a permutation of
     * [playlist]'s tracks — enforced again server-side by the `reorder` mode. */
    fun reorderPlaylist(playlist: Playlist, newOrderIds: List<Int>) {
        val purple = client ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { purple.reorderPlaylist(playlist.id, newOrderIds) }
                updatePlaylistLocally(playlist.copy(songIds = newOrderIds))
                if (_currentPlaylist.value?.id == playlist.id) {
                    val byId = _currentPlaylistTracks.value.associateBy { it.id }
                    _currentPlaylistTracks.value = newOrderIds.mapNotNull { byId[it] }
                }
            } catch (e: Exception) {
                _error.value = e.message
                // The order didn't persist — reload from the server so the UI doesn't drift.
                if (_currentPlaylist.value?.id == playlist.id) openPlaylist(playlist)
            }
        }
    }

    fun addToPlaylist(playlist: Playlist, track: Track) {
        val purple = client ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    purple.addToPlaylist(playlist.id, track.id)
                }
                if (track.id !in playlist.songIds) {
                    updatePlaylistLocally(playlist.copy(songIds = playlist.songIds + track.id))
                }
                if (_currentPlaylist.value?.id == playlist.id && _currentPlaylistTracks.value.none { it.id == track.id }) {
                    _currentPlaylistTracks.value = _currentPlaylistTracks.value + track
                }
            } catch (e: Exception) {
                _error.value = e.message
            }
        }
    }

    /** Adds several tracks at once — backs the dedicated "Add song" picker on the playlist page. */
    fun addTracksToPlaylist(playlist: Playlist, tracksToAdd: List<Track>) {
        if (tracksToAdd.isEmpty()) return
        val purple = client ?: return
        viewModelScope.launch {
            _isLoading.value = true
            try {
                withContext(Dispatchers.IO) {
                    tracksToAdd.forEach { purple.addToPlaylist(playlist.id, it.id) }
                }
                val newIds = tracksToAdd.map { it.id }.filter { it !in playlist.songIds }
                updatePlaylistLocally(playlist.copy(songIds = playlist.songIds + newIds))
                if (_currentPlaylist.value?.id == playlist.id) {
                    val existingIds = _currentPlaylistTracks.value.map { it.id }.toSet()
                    _currentPlaylistTracks.value = _currentPlaylistTracks.value + tracksToAdd.filter { it.id !in existingIds }
                }
            } catch (e: Exception) {
                _error.value = e.message
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun removeFromPlaylist(playlist: Playlist, track: Track) {
        val purple = client ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    purple.removeFromPlaylist(playlist.id, track.id)
                }
                updatePlaylistLocally(playlist.copy(songIds = playlist.songIds.filter { it != track.id }))
                if (_currentPlaylist.value?.id == playlist.id) {
                    _currentPlaylistTracks.value = _currentPlaylistTracks.value.filterNot { it.id == track.id }
                }
            } catch (e: Exception) {
                _error.value = e.message
            }
        }
    }

    fun deletePlaylist(playlist: Playlist) {
        val purple = client ?: return
        viewModelScope.launch {
            _isLoading.value = true
            try {
                withContext(Dispatchers.IO) {
                    purple.deletePlaylist(playlist.id)
                }
                if (_currentPlaylist.value?.id == playlist.id) closePlaylist()
                loadLibrary()
            } catch (e: Exception) {
                _error.value = e.message
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun editTrack(
        trackId: Int,
        title: String,
        artist: String,
        genre: String,
        album: String,
        newCover: ByteArray?,
        newCoverName: String?
    ) {
        val purple = client ?: return
        viewModelScope.launch {
            _isLoading.value = true
            try {
                withContext(Dispatchers.IO) {
                    purple.editTrack(trackId, title, artist, genre, album, newCover, newCoverName)
                }
                loadLibrary()
            } catch (e: Exception) {
                _error.value = e.message
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun deleteTrack(trackId: Int) {
        val purple = client ?: return
        viewModelScope.launch {
            _isLoading.value = true
            try {
                withContext(Dispatchers.IO) {
                    purple.deleteTrack(trackId)
                }
                loadLibrary()
            } catch (e: Exception) {
                _error.value = e.message
            } finally {
                _isLoading.value = false
            }
        }
    }

    fun playTrackAt(index: Int) {
        musicPlayer.playTrackAt(index) { t, fr -> playbackUrl(t, fr) }
    }

    /** Local-only queue edit — places [track] at the very end of the current queue (or starts
     * playing it immediately if nothing is playing yet). */
    fun addToQueue(track: Track) {
        musicPlayer.addToQueue(track) { t, fr -> playbackUrl(t, fr) }
    }

    /** Local-only queue edit — inserts [track] immediately after whatever's currently playing
     * (or starts playing it immediately if nothing is playing yet). */
    fun playNext(track: Track) {
        musicPlayer.playNext(track) { t, fr -> playbackUrl(t, fr) }
    }

    // The ordered list currently loaded into the player (shuffled or not)
    val activeQueue get() = musicPlayer.activeQueueFlow

    fun togglePlayPause() = musicPlayer.togglePlayPause()

    fun nextTrack() {
        musicPlayer.next { t, fr -> playbackUrl(t, fr) }
        if (!_offlineOnlyMode.value) {
            musicPlayer.currentTrack.value?.let { t ->
                client?.let { purple ->
                    viewModelScope.launch(Dispatchers.IO) { purple.incrementPlay(t.id) }
                }
            }
        }
    }

    fun previousTrack() {
        musicPlayer.previous { t, fr -> playbackUrl(t, fr) }
    }

    fun seekTo(ms: Long) = musicPlayer.seekTo(ms)

    fun toggleLoop() = musicPlayer.toggleLoop()

    /** Sets the playback speed for the current session only. */
    fun setPlaybackSpeed(speed: Float) = musicPlayer.setPlaybackSpeed(speed)

    /** Shuffle only ever reorders the queue that's actually playing — an artist page, album or
     * playlist shuffles its own songs, not the whole library. */
    fun toggleShuffle() {
        musicPlayer.toggleShuffle()
    }

    private fun startProgressUpdates() {
        progressJob?.cancel()
        progressJob = viewModelScope.launch {
            while (isActive) {
                if (musicPlayer.isPlaying.value) {
                    musicPlayer.updateProgress()
                }
                delay(250) // 250ms for smoother UI updates
            }
        }
    }

    override fun onCleared() {
        searchJob?.cancel()
        progressJob?.cancel()
        musicPlayer.release()
        downloadNotificationManager.clear()
        super.onCleared()
    }
}
