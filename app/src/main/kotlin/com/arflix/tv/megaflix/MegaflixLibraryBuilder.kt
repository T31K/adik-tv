package com.arflix.tv.megaflix

import com.arflix.tv.data.api.TmdbApi
import com.arflix.tv.data.model.DownloadStatus
import com.arflix.tv.data.model.MediaItem
import com.arflix.tv.data.model.MediaType
import com.arflix.tv.util.Constants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Turns the Megaflix feed into [MediaItem]s for the "My Library" catalog rows.
 *
 * Flat-file model: each feed row's `path` is a bare filename in the drive's Megaflix/
 * folder. Movies are one row = one card. Series are ONE ROW PER EPISODE sharing a
 * `tmdbId`; they are grouped into a single show card, and each episode's own file is
 * resolved at play time via [cachedEpisodePath] (keyed by tmdbId+season+episode).
 */
@Singleton
class MegaflixLibraryBuilder @Inject constructor(
    private val syncManager: MegaflixSyncManager,
    private val store: DownloadStateStore,
    private val tmdbApi: TmdbApi,
    private val streamCatalog: com.arflix.tv.stream.StreamCatalog
) {
    private val apiKey get() = Constants.TMDB_API_KEY

    // (tmdbId, tmdbSeason, tmdbEpisode) -> absolute local file path, READY episodes only.
    // Refreshed on every libraryItems() build; read synchronously at play time.
    @Volatile
    private var episodePathCache: Map<Triple<Int, Int, Int>, String> = emptyMap()

    // tmdbId -> absolute local file path, READY movies only. Used to restore the
    // detail screen's localUri (ARVIO drops it when it re-fetches metadata by id).
    @Volatile
    private var moviePathCache: Map<Int, String> = emptyMap()

    // Built movie list, cached and reused across the home's genre rows (TMDB is fetched
    // once per feed). Invalidated automatically when the feed list is replaced (each sync).
    @Volatile private var movieCache: List<MediaItem>? = null
    @Volatile private var movieCacheFeed: List<FeedItemDto>? = null
    @Volatile private var movieCacheStream: List<com.arflix.tv.stream.StreamMovieDto>? = null

    /** Synchronous per-episode lookup for the player: the drive copy, else the stream. Null if neither. */
    fun cachedEpisodePath(tmdbId: Int, season: Int, episode: Int): String? =
        episodePathCache[Triple(tmdbId, season, episode)]
            ?: streamCatalog.episodes.value
                .firstOrNull { it.tmdbId == tmdbId && it.season == season && it.episode == episode }
                ?.let { streamUri(it.id) }

    /** (season, episode) of every episode of a show this TV can play; empty for shows it has none of. */
    fun playableEpisodes(tmdbId: Int): Set<Pair<Int, Int>> =
        episodePathCache.keys.filter { it.first == tmdbId }.map { it.second to it.third }.toSet() +
            streamCatalog.episodes.value.filter { it.tmdbId == tmdbId }.map { it.season to it.episode }

    /** Synchronous movie file lookup (restores detail-screen localUri). Null if not downloaded. */
    fun cachedMoviePath(tmdbId: Int): String? = moviePathCache[tmdbId]

    suspend fun libraryItems(filter: MediaType?): List<MediaItem> = withContext(Dispatchers.IO) {
        val feed = syncManager.feedItems.value
        val streamMovies = streamCatalog.movies.value
        // Fast path: reuse the cached movie list across the home's genre rows.
        if (filter == MediaType.MOVIE) {
            movieCache?.let { if (movieCacheFeed === feed && movieCacheStream === streamMovies) return@withContext it }
        }
        val records = store.all()

        // Refresh the episode-path cache from ALL series rows that are downloaded.
        // Store as file:// URIs so the player treats them as local files (a bare
        // path gets "https://" prepended by the stream resolver → network error).
        episodePathCache = feed
            .filter { typeOf(it) == MediaType.TV && it.season != null && it.episode != null }
            .mapNotNull { item ->
                val rec = records[item.id]
                if (rec?.status == DownloadStatus.READY && rec.localFilePath != null)
                    Triple(item.tmdbId, item.season!!, item.episode!!) to toFileUri(rec.localFilePath)
                else null
            }.toMap()

        // Refresh the movie-path cache from ALL downloaded movie rows.
        val drivePaths = feed
            .filter { typeOf(it) == MediaType.MOVIE }
            .mapNotNull { item ->
                val rec = records[item.id]
                if (rec?.status == DownloadStatus.READY && rec.localFilePath != null)
                    item.tmdbId to toFileUri(rec.localFilePath) else null
            }.toMap()
        // Stream movies (R2, encrypted) are always ready. A movie already on the drive keeps the drive
        // copy; a feed movie that isn't downloaded yet is replaced by its stream copy.
        val streamOnly = streamMovies.filter { it.tmdbId > 0 && it.tmdbId !in drivePaths.keys }
        val streamIds = streamOnly.map { it.tmdbId }.toSet()
        moviePathCache = streamOnly.associate { it.tmdbId to streamUri(it.id) } + drivePaths

        val wanted = feed.filter { filter == null || typeOf(it) == filter }
            .filterNot { typeOf(it) == MediaType.MOVIE && it.tmdbId in streamIds }
        val includeMovies = filter == null || filter == MediaType.MOVIE
        val includeShows = filter == null || filter == MediaType.TV
        // One card per show, whether its episodes come from the drive, the stream or both.
        val driveShows = wanted.filter { typeOf(it) == MediaType.TV }.groupBy { it.tmdbId }
        val streamShows = streamCatalog.episodes.value.filter { it.tmdbId > 0 }.groupBy { it.tmdbId }

        val result = coroutineScope {
            val gate = Semaphore(6)
            val movies = wanted.filter { typeOf(it) == MediaType.MOVIE }
                .map { item -> async { gate.withPermit { buildMovieItem(item, records[item.id]) } } }
            val streams = if (includeMovies) streamOnly.map { s -> async { gate.withPermit { buildStreamItem(s) } } } else emptyList()
            val shows = if (includeShows) {
                (driveShows.keys + streamShows.keys).map { tmdbId ->
                    async {
                        gate.withPermit {
                            buildShowItem(tmdbId, driveShows[tmdbId].orEmpty(), records, streamShows[tmdbId]?.first()?.title)
                        }
                    }
                }
            } else emptyList()
            (movies + streams + shows).awaitAll()
        }
        if (filter == MediaType.MOVIE) {
            movieCache = result
            movieCacheFeed = feed
            movieCacheStream = streamMovies
        }
        result
    }

    private fun typeOf(item: FeedItemDto): MediaType =
        if (item.type.equals("series", true) || item.type.equals("tv", true)) MediaType.TV else MediaType.MOVIE

    private fun toFileUri(absPath: String): String =
        if (absPath.startsWith("file://") || absPath.contains("://")) absPath else "file://$absPath"

    private fun streamUri(id: String) = "$STREAM_SCHEME$id"

    /** A stream movie looks exactly like a drive movie; only its localUri scheme differs. */
    private suspend fun buildStreamItem(s: com.arflix.tv.stream.StreamMovieDto): MediaItem =
        movieMetadata(s.tmdbId, s.title, null).copy(
            localUri = streamUri(s.id), downloadStatus = DownloadStatus.READY, downloadProgress = 1f
        )

    private suspend fun buildMovieItem(item: FeedItemDto, record: DownloadRecord?): MediaItem {
        val status = record?.status ?: DownloadStatus.COMING_SOON
        val localUri = if (status == DownloadStatus.READY) record?.localFilePath?.let { toFileUri(it) } else null
        val base = movieMetadata(item.tmdbId, item.title, item.description)
        return base.copy(localUri = localUri, downloadStatus = status, downloadProgress = record?.progress ?: 0f)
    }

    /** TMDB art + metadata for a movie, falling back to the feed/stream title when TMDB is unreachable. */
    private suspend fun movieMetadata(tmdbId: Int, fallbackTitle: String, fallbackOverview: String?): MediaItem =
        runCatching {
            val d = tmdbApi.getMovieDetails(tmdbId, apiKey)
            MediaItem(
                id = tmdbId,
                title = d.title.takeIf { it.isNotBlank() } ?: fallbackTitle,
                overview = d.overview ?: fallbackOverview.orEmpty(),
                year = d.releaseDate?.take(4) ?: "",
                image = d.posterPath?.let { "${Constants.IMAGE_BASE}$it" }
                    ?: d.backdropPath?.let { "${Constants.BACKDROP_BASE}$it" } ?: "",
                backdrop = d.backdropPath?.let { "${Constants.BACKDROP_BASE_LARGE}$it" },
                originalLanguage = d.originalLanguage,
                genreIds = d.genres.map { it.id },
                companyIds = d.productionCompanies.map { it.id },
                mediaType = MediaType.MOVIE
            )
        }.getOrElse {
            MediaItem(id = tmdbId, title = fallbackTitle, overview = fallbackOverview.orEmpty(), mediaType = MediaType.MOVIE)
        }

    /** [streamTitle] is non-null when the show has stream episodes. */
    private suspend fun buildShowItem(
        tmdbId: Int,
        rows: List<FeedItemDto>,
        records: Map<String, DownloadRecord>,
        streamTitle: String?
    ): MediaItem {
        val statuses = rows.map { records[it.id]?.status ?: DownloadStatus.COMING_SOON }
        // Show is enterable/READY as soon as any episode can be played.
        val showStatus = when {
            streamTitle != null || statuses.any { it == DownloadStatus.READY } -> DownloadStatus.READY
            statuses.any { it == DownloadStatus.DOWNLOADING } -> DownloadStatus.DOWNLOADING
            statuses.any { it == DownloadStatus.FAILED } -> DownloadStatus.FAILED
            else -> DownloadStatus.COMING_SOON
        }
        val fallbackTitle = rows.firstOrNull()?.title ?: streamTitle ?: "Unknown"
        val base = runCatching {
            val d = tmdbApi.getTvDetails(tmdbId, apiKey)
            MediaItem(
                id = tmdbId,
                title = d.name.takeIf { it.isNotBlank() } ?: fallbackTitle,
                overview = d.overview ?: rows.firstOrNull()?.description.orEmpty(),
                year = d.firstAirDate?.take(4) ?: "",
                image = d.posterPath?.let { "${Constants.IMAGE_BASE}$it" }
                    ?: d.backdropPath?.let { "${Constants.BACKDROP_BASE}$it" } ?: "",
                backdrop = d.backdropPath?.let { "${Constants.BACKDROP_BASE_LARGE}$it" },
                originalLanguage = d.originalLanguage,
                mediaType = MediaType.TV
            )
        }.getOrElse {
            MediaItem(id = tmdbId, title = fallbackTitle, overview = rows.firstOrNull()?.description.orEmpty(), mediaType = MediaType.TV)
        }
        // A show has no single localUri — episode files resolve via cachedEpisodePath at play time.
        return base.copy(localUri = null, downloadStatus = showStatus, downloadProgress = 0f)
    }

    companion object {
        /** localUri scheme of stream movies; the player resolves it through StreamSession. */
        const val STREAM_SCHEME = "adikstream://"
    }
}
