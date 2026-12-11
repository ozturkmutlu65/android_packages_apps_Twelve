/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.datasources

import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import org.lineageos.twelve.R
import org.lineageos.twelve.datasources.youtubemusic.OnlineHistory
import org.lineageos.twelve.datasources.youtubemusic.YouTubeMusic
import org.lineageos.twelve.datasources.youtubemusic.YouTubeMusicClient
import org.lineageos.twelve.datasources.youtubemusic.YouTubeMusicClient.SearchFilter
import org.lineageos.twelve.datasources.youtubemusic.YouTubeMusicParser
import org.lineageos.twelve.datasources.youtubemusic.YtmHeader
import org.lineageos.twelve.datasources.youtubemusic.YtmItem
import org.lineageos.twelve.datasources.youtubemusic.YtmShelf
import org.lineageos.twelve.models.ActivityTab
import org.lineageos.twelve.models.Album
import org.lineageos.twelve.models.Artist
import org.lineageos.twelve.models.ArtistWorks
import org.lineageos.twelve.models.Audio
import org.lineageos.twelve.models.DataSourceInformation
import org.lineageos.twelve.models.Error
import org.lineageos.twelve.models.Genre
import org.lineageos.twelve.models.GenreContent
import org.lineageos.twelve.models.LocalizedString
import org.lineageos.twelve.models.Lyrics
import org.lineageos.twelve.models.MediaItem
import org.lineageos.twelve.models.MediaType
import org.lineageos.twelve.models.Playlist
import org.lineageos.twelve.models.ProviderIdentifier
import org.lineageos.twelve.models.ProviderType
import org.lineageos.twelve.models.Result
import org.lineageos.twelve.models.Result.Companion.getOrNull
import org.lineageos.twelve.models.Result.Companion.map
import org.lineageos.twelve.models.SortingRule
import org.lineageos.twelve.models.Thumbnail
import org.lineageos.twelve.repositories.ProvidersRepository

/**
 * YouTube Music backed data source. Anonymous and read only: no playlists, favorites or
 * listening history are written back.
 */
class YouTubeMusicDataSource(
    coroutineScope: CoroutineScope,
    providersRepository: ProvidersRepository,
) : MediaDataSource {
    private class YouTubeMusicInstance(
        val client: YouTubeMusicClient,
    ) : ProvidersManager.Instance {
        override suspend fun isMediaItemCompatible(mediaItemUri: Uri) =
            mediaItemUri.scheme == SCHEME && mediaItemUri.authority == AUTHORITY
    }

    private val providersManager = ProvidersManager(
        coroutineScope,
        providersRepository,
        ProviderType.YOUTUBE_MUSIC,
    ) { _, _ ->
        YouTubeMusicInstance(YouTubeMusic.client)
    }

    /**
     * Items we've already seen, so that opening or playing them doesn't need a request.
     */
    private val audioCache = LruCache<String, Audio>(AUDIO_CACHE_SIZE)

    override fun status(
        providerIdentifier: ProviderIdentifier,
    ) = providersManager.mapWithInstanceOf(providerIdentifier) {
        Result.Success(
            listOf(
                DataSourceInformation(
                    "region",
                    LocalizedString.StringResIdLocalizedString(R.string.youtube_music_region),
                    LocalizedString.StringLocalizedString(YouTubeMusic.region),
                ),
                DataSourceInformation(
                    "language",
                    LocalizedString.StringResIdLocalizedString(R.string.youtube_music_language),
                    LocalizedString.StringLocalizedString(YouTubeMusic.language),
                ),
            )
        )
    }

    override suspend fun mediaTypeOf(
        mediaItemUri: Uri,
    ) = providersManager.doWithInstanceOf(mediaItemUri) {
        when (mediaItemUri.pathSegments.firstOrNull()) {
            AUDIO_PATH -> Result.Success(MediaType.AUDIO)
            ALBUM_PATH -> Result.Success(MediaType.ALBUM)
            ARTIST_PATH -> Result.Success(MediaType.ARTIST)
            PLAYLIST_PATH -> Result.Success(MediaType.PLAYLIST)
            else -> Result.Failure(Error.NOT_FOUND)
        }
    }.getOrNull()

    override fun providerOf(mediaItemUri: Uri) = providersManager.providerOf(mediaItemUri)

    /**
     * Bumped to load the home page again (pull to refresh).
     */
    private val activityRefreshTrigger = MutableStateFlow(0)

    private val _isRefreshingActivity = MutableStateFlow(false)

    /**
     * Whether a pull to refresh is still loading. Tracked here rather than by watching for a
     * new page: an unchanged page doesn't emit anything, which left the spinner on.
     */
    val isRefreshingActivity = _isRefreshingActivity.asStateFlow()

    fun refreshActivity() {
        _isRefreshingActivity.value = true
        activityRefreshTrigger.update { it + 1 }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun activity(
        providerIdentifier: ProviderIdentifier,
    ) = activityRefreshTrigger.flatMapLatest { trigger ->
        loadActivity(providerIdentifier, trigger)
    }

    /**
     * The last home page, reused when coming back to it shortly after: building it takes a
     * dozen requests, and too many of them get the anonymous session rate limited.
     */
    private data class CachedActivity(
        val key: Pair<Int, String?>,
        val atMs: Long,
        val tabs: List<ActivityTab>,
    )

    @Volatile
    private var cachedActivity: CachedActivity? = null

    private fun loadActivity(
        providerIdentifier: ProviderIdentifier,
        trigger: Int,
    ) = providersManager.mapWithInstanceOf(providerIdentifier) {
        // A new refresh or a new song played since gives a new page
        val key = trigger to OnlineHistory.recent().firstOrNull()?.videoId
        val now = SystemClock.elapsedRealtime()
        cachedActivity?.takeIf { it.key == key && now - it.atMs < ACTIVITY_CACHE_MS }?.let {
            _isRefreshingActivity.value = false
            return@mapWithInstanceOf Result.Success(it.tabs)
        }

        val result: Result<List<ActivityTab>, Error> = coroutineScope {
            // "For you": songs like the last ones played, and the last ones played
            val history = OnlineHistory.recent()
            val seeds = history.distinctBy { it.artistName ?: it.videoId }.take(FOR_YOU_SEEDS)
            val forYouDeferred = seeds.map { seed ->
                async { similarShelf(client, seed) }
            }

            val homeDeferred = async {
                client.homePages().getOrNull()?.flatMap { YouTubeMusicParser.parseShelves(it) }
            }
            val chartsDeferred = async {
                client.charts().getOrNull()?.let { YouTubeMusicParser.parseShelves(it) }
            }
            val newReleasesDeferred = async {
                client.newReleases().getOrNull()?.let { YouTubeMusicParser.parseShelves(it) }
            }

            val home = homeDeferred.await().orEmpty()
            val charts = chartsDeferred.await().orEmpty()
            val newReleases = newReleasesDeferred.await().orEmpty()

            val hits = hitSongs(client, charts)
            val forYou = forYouDeferred.mapNotNull { it.await() }
            val recentlyPlayed = history.takeIf { it.size >= MIN_RECENTLY_PLAYED }?.let {
                YtmShelf(
                    null,
                    it.map { entry ->
                        YtmItem(
                            kind = YtmItem.Kind.SONG,
                            id = entry.videoId,
                            title = entry.title,
                            artistName = entry.artistName,
                            albumTitle = entry.albumTitle,
                            durationMs = entry.durationMs,
                            thumbnailUrl = entry.thumbnailUrl,
                        )
                    }
                )
            }

            // Keys for de-duplication: personal shelves must not clash with YouTube's titles
            val shelfTitles = buildMap<YtmShelf, String> {
                hits?.let { put(it, "hits") }
                recentlyPlayed?.let { put(it, "recently_played") }
                forYou.forEachIndexed { index, shelf -> put(shelf, "for_you_$index") }
            }

            // Personal sections first, the most recent one as big cards
            val shelves = buildList {
                forYou.firstOrNull()?.let { add(it) }
                hits?.let { add(it) }
                recentlyPlayed?.let { add(it) }
                addAll(forYou.drop(1))
                addAll(home)
                addAll(charts)
                addAll(newReleases)
            }
                .filter { it.items.isNotEmpty() }
                .distinctBy { shelfTitles[it] ?: it.title ?: it.items.first().id }

            when (shelves.isEmpty()) {
                true -> Result.Failure(Error.IO)
                false -> Result.Success(
                    shelves.mapIndexed { index, shelf ->
                        ActivityTab(
                            "youtube_music_${shelfTitles[shelf] ?: shelf.title ?: index}",
                            when {
                                shelf === hits -> LocalizedString.StringResIdLocalizedString(
                                    R.string.youtube_music_hits
                                )

                                shelf === recentlyPlayed ->
                                    LocalizedString.StringResIdLocalizedString(
                                        R.string.youtube_music_recently_played
                                    )

                                shelf in forYou -> LocalizedString.StringResIdLocalizedString(
                                    R.string.youtube_music_similar_to,
                                    listOf(shelf.title.orEmpty()),
                                )

                                else -> LocalizedString.StringLocalizedString(
                                    shelf.title.orEmpty()
                                )
                            },
                            shelf.items.distinctBy { it.kind to it.id }
                                .map { item -> item.toMediaItem() },
                        )
                    }
                )
            }
        }

        if (result is Result.Success) {
            cachedActivity = CachedActivity(key, now, result.data)
        }

        _isRefreshingActivity.value = false

        result
    }

    /**
     * Songs like [seed], from YouTube Music's radio of it. The shelf title is the seed's title.
     */
    private suspend fun similarShelf(
        client: YouTubeMusicClient,
        seed: OnlineHistory.Entry,
    ): YtmShelf? {
        val songs = client.radio(seed.videoId).getOrNull()
            ?.let { YouTubeMusicParser.parseQueue(it) }
            ?.filter { it.id != seed.videoId }
            ?.distinctBy { it.id }
            ?.take(MAX_SIMILAR_SONGS)
            ?.takeIf { it.isNotEmpty() }
            ?: return null

        return YtmShelf(seed.title ?: seed.artistName, songs)
    }

    /**
     * The current hit songs of the region. Charts either list them directly or link to a
     * "Top songs" playlist, in which case its songs are loaded.
     */
    private suspend fun hitSongs(
        client: YouTubeMusicClient,
        charts: List<YtmShelf>,
    ): YtmShelf? {
        charts.firstOrNull { shelf ->
            shelf.items.count { it.kind == YtmItem.Kind.SONG } >= MIN_HIT_SONGS
        }?.let { shelf ->
            return YtmShelf(shelf.title, shelf.items.filter { it.kind == YtmItem.Kind.SONG })
        }

        val playlist = charts.firstNotNullOfOrNull { shelf ->
            shelf.items.firstOrNull { it.kind == YtmItem.Kind.PLAYLIST }
        } ?: return null

        val songs = client.browse(playlist.id).getOrNull()
            ?.let { YouTubeMusicParser.parseAllItems(it) }
            ?.filter { it.kind == YtmItem.Kind.SONG }
            ?.distinctBy { it.id }
            ?.take(MAX_HIT_SONGS)
            ?.takeIf { it.size >= MIN_HIT_SONGS }
            ?: return null

        return YtmShelf(playlist.title, songs)
    }

    // There's no "whole library" on an anonymous account, so lists are empty, except for audios
    // which are used by "Play random songs": give the songs from the home page.

    override fun albums(
        providerIdentifier: ProviderIdentifier,
        sortingRule: SortingRule,
    ) = providersManager.mapWithInstanceOf(providerIdentifier) {
        Result.Success(listOf<Album>())
    }

    override fun artists(
        providerIdentifier: ProviderIdentifier,
        sortingRule: SortingRule,
    ) = providersManager.mapWithInstanceOf(providerIdentifier) {
        Result.Success(listOf<Artist>())
    }

    override fun audios(
        providerIdentifier: ProviderIdentifier,
        sortingRule: SortingRule,
    ) = providersManager.mapWithInstanceOf(providerIdentifier) {
        val charts = client.charts().getOrNull()
            ?.let { YouTubeMusicParser.parseShelves(it) }
            .orEmpty()
        val hits = hitSongs(client, charts)?.items.orEmpty()

        client.home().map { response ->
            (hits + YouTubeMusicParser.parseAllItems(response))
                .filter { it.kind == YtmItem.Kind.SONG }
                .distinctBy { it.id }
                .map { it.toAudio() }
        }
    }

    override fun genres(
        providerIdentifier: ProviderIdentifier,
        sortingRule: SortingRule,
    ) = providersManager.mapWithInstanceOf(providerIdentifier) {
        Result.Success(listOf<Genre>())
    }

    override fun playlists(
        providerIdentifier: ProviderIdentifier,
        sortingRule: SortingRule,
    ) = providersManager.mapWithInstanceOf(providerIdentifier) {
        Result.Success(listOf<Playlist>())
    }

    override fun search(
        providerIdentifier: ProviderIdentifier,
        query: String,
    ) = providersManager.mapWithInstanceOf(providerIdentifier) {
        coroutineScope {
            val artists = async { searchItems(client, query, SearchFilter.ARTISTS) }
            val songs = async { searchItems(client, query, SearchFilter.SONGS) }
            val albums = async { searchItems(client, query, SearchFilter.ALBUMS) }
            val playlists = async { searchItems(client, query, SearchFilter.PLAYLISTS) }

            val results = listOf(artists, songs, albums, playlists).map { it.await() }

            when {
                results.all { it == null } -> Result.Failure(Error.IO)
                else -> Result.Success(
                    buildList<MediaItem<*>> {
                        results[0]?.take(MAX_SEARCH_ARTISTS)?.let { addAll(it) }
                        results[1]?.let { addAll(it) }
                        results[2]?.take(MAX_SEARCH_ALBUMS)?.let { addAll(it) }
                        results[3]?.take(MAX_SEARCH_PLAYLISTS)?.let { addAll(it) }
                    }
                )
            }
        }
    }

    override fun audio(audioUri: Uri) = providersManager.mapWithInstanceOf(audioUri) {
        val videoId = audioUri.lastPathSegment ?: return@mapWithInstanceOf Result.Failure(
            Error.NOT_FOUND
        )

        audioCache.get(videoId)?.let {
            return@mapWithInstanceOf Result.Success(it)
        }

        Log.i(LOG_TAG, "$videoId isn't cached, fetching its details")

        client.videoDetails(videoId).map { details ->
            YtmItem(
                kind = YtmItem.Kind.SONG,
                id = details.videoId,
                title = details.title,
                artistName = details.author,
                artistId = details.channelId,
                durationMs = details.durationMs,
                thumbnailUrl = details.thumbnailUrl,
            ).toAudio()
        }
    }

    override fun album(albumUri: Uri) = providersManager.mapWithInstanceOf(albumUri) {
        val browseId = albumUri.lastPathSegment ?: return@mapWithInstanceOf Result.Failure(
            Error.NOT_FOUND
        )

        client.browse(browseId).map { response ->
            val header = YouTubeMusicParser.parseHeader(response)
            val album = YtmItem(
                kind = YtmItem.Kind.ALBUM,
                id = browseId,
                title = header?.title,
                artistName = header?.artistName,
                artistId = header?.artistId,
                year = header?.year,
                thumbnailUrl = header?.thumbnailUrl,
            )

            val tracks = YouTubeMusicParser.parseAllItems(response)
                .filter { it.kind == YtmItem.Kind.SONG }
                .distinctBy { it.id }
                .mapIndexed { index, item ->
                    // Tracks only link their artist when it differs from the album's one
                    val hasOwnArtist = item.artistId != null
                    item.copy(
                        artistName = when (hasOwnArtist) {
                            true -> item.artistName
                            false -> header?.artistName ?: item.artistName
                        },
                        artistId = item.artistId ?: header?.artistId,
                        albumTitle = album.title,
                        albumId = browseId,
                        year = album.year,
                        thumbnailUrl = item.thumbnailUrl ?: header?.thumbnailUrl,
                    ).toAudio(trackNumber = index + 1)
                }

            album.toAlbum() to tracks
        }
    }

    override fun artist(artistUri: Uri) = providersManager.mapWithInstanceOf(artistUri) {
        val browseId = artistUri.lastPathSegment ?: return@mapWithInstanceOf Result.Failure(
            Error.NOT_FOUND
        )

        client.browse(browseId).map { response ->
            val header = YouTubeMusicParser.parseHeader(response)
            val items = YouTubeMusicParser.parseAllItems(response)

            val artist = YtmItem(
                kind = YtmItem.Kind.ARTIST,
                id = browseId,
                title = header?.title,
                thumbnailUrl = header?.thumbnailUrl,
            ).toArtist()

            artist to ArtistWorks(
                albums = items.filter { it.kind == YtmItem.Kind.ALBUM }
                    .distinctBy { it.id }
                    .map { it.toAlbum() },
                appearsInAlbum = listOf(),
                appearsInPlaylist = items.filter { it.kind == YtmItem.Kind.PLAYLIST }
                    .distinctBy { it.id }
                    .map { it.toPlaylist() },
                audios = items.filter { it.kind == YtmItem.Kind.SONG }
                    .distinctBy { it.id }
                    .map {
                        it.copy(
                            artistName = it.artistName ?: header?.title,
                            artistId = it.artistId ?: browseId,
                        ).toAudio()
                    },
            )
        }
    }

    override fun genre(genreUri: Uri) =
        flowOf<MediaRequestStatus<Pair<Genre, GenreContent>>>(
            Result.Failure(Error.NOT_IMPLEMENTED)
        )

    override fun playlist(playlistUri: Uri) = providersManager.mapWithInstanceOf(playlistUri) {
        val browseId = playlistUri.lastPathSegment ?: return@mapWithInstanceOf Result.Failure(
            Error.NOT_FOUND
        )

        client.browse(browseId).map { response ->
            val header: YtmHeader? = YouTubeMusicParser.parseHeader(response)

            val playlist = YtmItem(
                kind = YtmItem.Kind.PLAYLIST,
                id = browseId,
                title = header?.title,
                thumbnailUrl = header?.thumbnailUrl,
            ).toPlaylist()

            val tracks = YouTubeMusicParser.parseAllItems(response)
                .filter { it.kind == YtmItem.Kind.SONG }
                .distinctBy { it.id }
                .map { it.toAudio() }

            playlist to tracks
        }
    }

    override fun audioPlaylistsStatus(audioUri: Uri) =
        flowOf<MediaRequestStatus<List<Pair<Playlist, Boolean>>>>(Result.Success(listOf()))

    override fun lyrics(audioUri: Uri) =
        flowOf<MediaRequestStatus<Lyrics>>(Result.Failure(Error.NOT_IMPLEMENTED))

    override suspend fun createPlaylist(
        providerIdentifier: ProviderIdentifier,
        name: String,
    ): MediaRequestStatus<Uri> = Result.Failure(Error.NOT_IMPLEMENTED)

    override suspend fun renamePlaylist(
        playlistUri: Uri,
        name: String,
    ): MediaRequestStatus<Unit> = Result.Failure(Error.NOT_IMPLEMENTED)

    override suspend fun deletePlaylist(
        playlistUri: Uri,
    ): MediaRequestStatus<Unit> = Result.Failure(Error.NOT_IMPLEMENTED)

    override suspend fun addAudioToPlaylist(
        playlistUri: Uri,
        audioUri: Uri,
    ): MediaRequestStatus<Unit> = Result.Failure(Error.NOT_IMPLEMENTED)

    override suspend fun removeAudioFromPlaylist(
        playlistUri: Uri,
        audioUri: Uri,
    ): MediaRequestStatus<Unit> = Result.Failure(Error.NOT_IMPLEMENTED)

    override suspend fun onAudioPlayed(
        audioUri: Uri,
        positionMs: Long,
    ): MediaRequestStatus<Unit> = Result.Success(Unit)

    override suspend fun setFavorite(
        audioUri: Uri,
        isFavorite: Boolean,
    ): MediaRequestStatus<Unit> = Result.Failure(Error.NOT_IMPLEMENTED)

    /**
     * Songs similar to the given one, to keep playing after it. The song itself is left out.
     */
    suspend fun related(audioUri: Uri): List<Audio> {
        if (audioUri.scheme != SCHEME || audioUri.pathSegments.firstOrNull() != AUDIO_PATH) {
            return listOf()
        }
        val videoId = audioUri.lastPathSegment ?: return listOf()

        val response = when (val result = YouTubeMusic.client.radio(videoId)) {
            is Result.Success -> result.data
            is Result.Failure -> {
                Log.w(LOG_TAG, "Radio of $videoId failed: ${result.error}")
                return listOf()
            }
        }

        return YouTubeMusicParser.parseQueue(response)
            .also { Log.i(LOG_TAG, "Radio of $videoId has ${it.size} songs") }
            .filter { it.id != videoId }
            .distinctBy { it.id }
            .map { it.toAudio() }
    }

    private suspend fun searchItems(
        client: YouTubeMusicClient,
        query: String,
        filter: SearchFilter,
    ) = client.search(query, filter).map { response ->
        YouTubeMusicParser.parseAllItems(response)
            .distinctBy { it.kind to it.id }
            .map { it.toMediaItem() }
    }.getOrNull()

    // Mapping

    private fun YtmItem.toMediaItem(): MediaItem<*> = when (kind) {
        YtmItem.Kind.SONG -> toAudio()
        YtmItem.Kind.ALBUM -> toAlbum()
        YtmItem.Kind.ARTIST -> toArtist()
        YtmItem.Kind.PLAYLIST -> toPlaylist()
    }

    private fun YtmItem.toAudio(trackNumber: Int? = null) = Audio.Builder(audioUri(id))
        .setPlaybackUri(streamUri(id))
        .setTitle(title)
        .setType(Audio.Type.MUSIC)
        .setDurationMs(durationMs)
        .setArtistUri(artistId?.let { artistUri(it) })
        .setArtistName(artistName)
        .setAlbumUri(albumId?.let { albumUri(it) })
        .setAlbumTitle(albumTitle)
        .setTrackNumber(trackNumber)
        .setYear(year)
        .setThumbnail(thumbnail())
        .build()
        .also { audioCache.put(id, it) }

    private fun YtmItem.toAlbum() = Album.Builder(albumUri(id))
        .setTitle(title)
        .setArtistUri(artistId?.let { artistUri(it) })
        .setArtistName(artistName)
        .setYear(year)
        .setThumbnail(thumbnail())
        .build()

    private fun YtmItem.toArtist() = Artist.Builder(artistUri(id))
        .setName(title)
        .setThumbnail(thumbnail())
        .build()

    private fun YtmItem.toPlaylist() = Playlist.Builder(playlistUri(id))
        .setName(title)
        .setType(Playlist.Type.PLAYLIST)
        .setThumbnail(thumbnail())
        .build()

    private fun YtmItem.thumbnail() = Thumbnail.Builder()
        .setUri(thumbnailUrl?.toUri())
        .build()

    companion object {
        private const val LOG_TAG = "YouTubeMusicDataSource"

        const val SCHEME = "ytmusic"
        private const val AUTHORITY = "music"

        private const val AUDIO_PATH = "audio"
        private const val ALBUM_PATH = "album"
        private const val ARTIST_PATH = "artist"
        private const val PLAYLIST_PATH = "playlist"

        /**
         * Scheme of the playback URIs, resolved to real stream URLs right before playback by
         * [org.lineageos.twelve.datasources.youtubemusic.YouTubeMusicStreamResolver].
         */
        const val STREAM_SCHEME = "ytmstream"

        private const val AUDIO_CACHE_SIZE = 1000

        private const val MAX_SEARCH_ARTISTS = 3
        private const val MAX_SEARCH_ALBUMS = 10
        private const val MAX_SEARCH_PLAYLISTS = 10

        private const val ACTIVITY_CACHE_MS = 15 * 60 * 1000L

        private const val FOR_YOU_SEEDS = 3
        private const val MAX_SIMILAR_SONGS = 25
        private const val MIN_RECENTLY_PLAYED = 3

        private const val MIN_HIT_SONGS = 5
        private const val MAX_HIT_SONGS = 50

        private fun baseUri() = Uri.Builder().scheme(SCHEME).authority(AUTHORITY)

        private fun audioUri(id: String) = baseUri().appendPath(AUDIO_PATH).appendPath(id).build()
        private fun albumUri(id: String) = baseUri().appendPath(ALBUM_PATH).appendPath(id).build()
        private fun artistUri(id: String) =
            baseUri().appendPath(ARTIST_PATH).appendPath(id).build()

        private fun playlistUri(id: String) =
            baseUri().appendPath(PLAYLIST_PATH).appendPath(id).build()

        private fun streamUri(videoId: String) = Uri.Builder()
            .scheme(STREAM_SCHEME)
            .authority(AUDIO_PATH)
            .appendPath(videoId)
            .build()
    }
}
