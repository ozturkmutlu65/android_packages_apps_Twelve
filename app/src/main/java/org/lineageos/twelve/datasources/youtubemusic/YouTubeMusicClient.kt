/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.datasources.youtubemusic

import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Cache
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.lineageos.twelve.ext.executeAsync
import org.lineageos.twelve.models.Error
import org.lineageos.twelve.models.Result
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.exceptions.ExtractionException
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamExtractor
import org.schabi.newpipe.extractor.stream.Stream as NewPipeStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Minimal YouTube Music client. Anonymous, read only.
 *
 * Browsing and search go straight to YouTube Music's InnerTube API. Playable streams come from
 * NewPipe Extractor, which keeps up with YouTube's player changes (signature and throttling
 * parameter deobfuscation, working clients).
 *
 * @param language Interface language (hl), e.g. "tr"
 * @param region Content region (gl), e.g. "TR". This decides what the home page shows
 */
class YouTubeMusicClient(
    private val language: String = Locale.getDefault().language.ifEmpty { "en" },
    private val region: String = Locale.getDefault().country.ifEmpty { "US" },
    cache: Cache? = null,
) {
    /**
     * A resolved, directly playable audio stream.
     *
     * @param url The googlevideo URL
     * @param userAgent The user agent that must be used to fetch it
     * @param mimeType The stream MIME type, e.g. audio/webm
     * @param expiresAtMs When the URL stops working
     */
    data class Stream(
        val url: String,
        val userAgent: String,
        val mimeType: String?,
        val expiresAtMs: Long,
    )

    /**
     * Basic details from the player endpoint, used when an item isn't cached.
     */
    data class VideoDetails(
        val videoId: String,
        val title: String?,
        val author: String?,
        val channelId: String?,
        val durationMs: Long?,
        val thumbnailUrl: String?,
    )

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .cache(cache)
        .build()

    @Volatile
    private var visitorData: String? = null

    private val streamCache = ConcurrentHashMap<String, Stream>()

    init {
        initNewPipe(okHttpClient, language, region)
    }

    // Metadata

    suspend fun home() = browse(HOME_BROWSE_ID)

    /**
     * The home page and up to [maxContinuations] more pages of it. The first page only has a
     * handful of shelves, the rest come as continuations.
     */
    suspend fun homePages(maxContinuations: Int = 4): Result<List<JsonElement>, Error> {
        val first = when (val result = home()) {
            is Result.Success -> result.data
            is Result.Failure -> return Result.Failure(result.error)
        }

        val pages = mutableListOf(first)
        var continuation = YouTubeMusicParser.continuation(first)

        repeat(maxContinuations) {
            val current = continuation ?: return@repeat
            val page = browseContinuation(current).let {
                (it as? Result.Success)?.data
            } ?: return@repeat

            pages.add(page)
            continuation = YouTubeMusicParser.continuation(page)
        }

        return Result.Success(pages)
    }

    /**
     * Charts of [region]: top songs, top videos, top artists, trending.
     */
    suspend fun charts() = request(
        InnerTubeClient.WEB_REMIX,
        "browse",
    ) {
        put("browseId", CHARTS_BROWSE_ID)
        putJsonObject("formData") {
            put("selectedValues", JsonArray(listOf(JsonPrimitive(region))))
        }
    }

    suspend fun newReleases() = browse(NEW_RELEASES_BROWSE_ID)

    /**
     * YouTube Music's radio for a song: the songs it would play next, like its "Up next" tab.
     */
    suspend fun radio(videoId: String) = request(
        InnerTubeClient.WEB_REMIX,
        "next",
    ) {
        put("videoId", videoId)
        put("playlistId", "RDAMVM$videoId")
        put("isAudioOnly", true)
        put("enablePersistentPlaylistPanel", true)
        put("tunerSettingValue", "AUTOMIX_SETTING_NORMAL")
    }

    private suspend fun browseContinuation(
        continuation: YouTubeMusicParser.Continuation,
    ) = when (continuation.legacy) {
        true -> request(
            InnerTubeClient.WEB_REMIX,
            "browse",
            "&ctoken=${continuation.token}&continuation=${continuation.token}&type=next",
        ) {}

        false -> request(
            InnerTubeClient.WEB_REMIX,
            "browse",
        ) {
            put("continuation", continuation.token)
        }
    }

    suspend fun browse(browseId: String) = request(
        InnerTubeClient.WEB_REMIX,
        "browse",
    ) {
        put("browseId", browseId)
    }

    suspend fun search(query: String, filter: SearchFilter? = null) = request(
        InnerTubeClient.WEB_REMIX,
        "search",
    ) {
        put("query", query)
        filter?.let { put("params", it.params) }
    }

    suspend fun videoDetails(videoId: String): Result<VideoDetails, Error> = withContext(
        Dispatchers.IO
    ) {
        try {
            val extractor = fetchStreamExtractor(videoId)

            // We'll most likely play it right after, keep the stream around
            pickAudioStream(extractor)?.let { streamCache[videoId] = it }

            Result.Success(
                VideoDetails(
                    videoId = videoId,
                    title = runCatching { extractor.name }.getOrNull(),
                    author = runCatching { extractor.uploaderName }.getOrNull()
                        ?.removeSuffix(" - Topic"),
                    channelId = runCatching { extractor.uploaderUrl }.getOrNull()
                        ?.substringAfter("/channel/", "")
                        ?.substringBefore("/")
                        ?.takeIf { it.isNotEmpty() },
                    durationMs = runCatching { extractor.length }.getOrNull()
                        ?.takeIf { it > 0 }
                        ?.let { it * 1000 },
                    thumbnailUrl = runCatching { extractor.thumbnails }.getOrNull()
                        ?.maxByOrNull { it.height }
                        ?.url,
                )
            )
        } catch (e: IOException) {
            Log.e(LOG_TAG, "Failed to fetch details of $videoId", e)
            Result.Failure(Error.IO)
        } catch (e: ExtractionException) {
            Log.e(LOG_TAG, "Failed to extract details of $videoId", e)
            Result.Failure(Error.NOT_FOUND)
        } catch (e: Exception) {
            // NewPipe's JavaScript handling can throw pretty much anything
            Log.e(LOG_TAG, "Unexpected error while getting details of $videoId", e)
            Result.Failure(Error.INVALID_RESPONSE)
        }
    }

    // Streams

    /**
     * Resolve a playable audio stream. This blocks, call it from a background thread
     * (Media3 loader threads are fine).
     */
    fun resolveStreamBlocking(videoId: String): Stream? {
        streamCache[videoId]?.takeIf {
            it.expiresAtMs - System.currentTimeMillis() > STREAM_EXPIRY_MARGIN_MS
        }?.let { return it }

        Log.i(LOG_TAG, "Resolving stream of $videoId")
        failureReasons.remove(videoId)

        val stream = try {
            pickAudioStream(fetchStreamExtractor(videoId), videoId)
        } catch (e: IOException) {
            Log.e(LOG_TAG, "Failed to fetch streams of $videoId", e)
            failureReasons[videoId] = describe(e)
            null
        } catch (e: ExtractionException) {
            Log.e(LOG_TAG, "Failed to extract streams of $videoId", e)
            failureReasons[videoId] = describe(e)
            null
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Unexpected error while resolving $videoId", e)
            failureReasons[videoId] = describe(e)
            null
        }

        when (stream) {
            null -> Log.w(LOG_TAG, "No playable audio stream for $videoId")
            else -> streamCache[videoId] = stream
        }

        return stream
    }

    /**
     * Why the last resolution of [videoId] failed, for the error shown to the user.
     */
    fun failureReason(videoId: String): String? = failureReasons[videoId]

    private val failureReasons = ConcurrentHashMap<String, String>()

    private fun describe(e: Throwable) = buildString {
        append(e::class.java.simpleName)
        e.message?.takeIf { it.isNotBlank() }?.let { append(": ").append(it.take(200)) }
    }

    fun invalidateStream(videoId: String) {
        streamCache.remove(videoId)
    }

    private fun fetchStreamExtractor(videoId: String): StreamExtractor =
        ServiceList.YouTube.getStreamExtractor("$WATCH_URL$videoId").apply {
            fetchPage()
        }

    /**
     * Pick the best progressive audio stream, preferring the original audio track and Opus.
     */
    private fun pickAudioStream(extractor: StreamExtractor, videoId: String? = null): Stream? {
        val allAudioStreams = try {
            extractor.audioStreams
        } catch (e: ExtractionException) {
            Log.e(LOG_TAG, "Failed to get audio streams", e)
            listOf()
        }
        val streams = allAudioStreams.filter {
            it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP
        }

        val original = streams.filter {
            it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL
        }

        val best: NewPipeStream = original.ifEmpty { streams }
            .maxWithOrNull(
                compareBy<AudioStream> {
                    if (it.format == MediaFormat.WEBMA_OPUS) 1 else 0
                }.thenBy { it.averageBitrate }
            )
            ?: muxedFallback(extractor)
            ?: run {
                val formats = allAudioStreams.joinToString {
                    "${it.format}/${it.deliveryMethod}"
                }
                Log.w(LOG_TAG, "No progressive stream, got: $formats")
                videoId?.let { failureReasons[it] = "No progressive stream ($formats)" }
                return null
            }

        Log.i(LOG_TAG, "Picked ${best.format} (${best.deliveryMethod})")

        val url = best.content
        val expire = Uri.parse(url).getQueryParameter("expire")?.toLongOrNull()
            ?.let { it * 1000 }
            ?: (System.currentTimeMillis() + DEFAULT_STREAM_LIFETIME_MS)

        return Stream(
            url = url,
            userAgent = when (YoutubeParsingHelper.isVisionOsStreamingUrl(url)) {
                true -> YoutubeParsingHelper.getVisionOsUserAgent(null)
                false -> NewPipeDownloader.USER_AGENT
            },
            mimeType = best.format?.mimeType,
            expiresAtMs = expire,
        )
    }

    private suspend fun request(
        client: InnerTubeClient,
        endpoint: String,
        extraQuery: String = "",
        body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): Result<JsonElement, Error> = withContext(Dispatchers.IO) {
        val json = buildJsonObject {
            putContext(client)
            body()
        }

        try {
            val response = okHttpClient.newCall(buildRequest(client, endpoint, json, extraQuery))
                .executeAsync()

            response.use {
                if (!it.isSuccessful) {
                    Log.w(LOG_TAG, "$endpoint returned HTTP ${it.code}")
                    return@withContext Result.Failure(
                        when (it.code) {
                            404 -> Error.NOT_FOUND
                            else -> Error.INVALID_RESPONSE
                        }
                    )
                }

                val element = Json.parseToJsonElement(
                    it.body?.string() ?: throw IOException("Empty $endpoint response")
                )
                YouTubeMusicParser.visitorData(element)?.let { data -> visitorData = data }

                Result.Success(element)
            }
        } catch (e: IOException) {
            Log.e(LOG_TAG, "$endpoint request failed", e)
            Result.Failure(Error.IO)
        } catch (e: IllegalArgumentException) {
            Log.e(LOG_TAG, "Invalid $endpoint response", e)
            Result.Failure(Error.DESERIALIZATION)
        }
    }

    private fun buildRequest(
        client: InnerTubeClient,
        endpoint: String,
        json: JsonObject,
        extraQuery: String = "",
    ) = Request.Builder()
        .url("${client.baseUrl}$endpoint?prettyPrint=false$extraQuery")
        .post(json.toString().toRequestBody(JSON_MEDIA_TYPE))
        .header("User-Agent", client.userAgent)
        .header("X-YouTube-Client-Name", client.clientId.toString())
        .header("X-YouTube-Client-Version", client.clientVersion)
        .apply {
            visitorData?.let { header("X-Goog-Visitor-Id", it) }
            if (client.isWebRemix) {
                header("Origin", "https://music.youtube.com")
                header("Referer", "https://music.youtube.com/")
            }
        }
        .build()

    private fun kotlinx.serialization.json.JsonObjectBuilder.putContext(
        client: InnerTubeClient,
    ) {
        putJsonObject("context") {
            putJsonObject("client") {
                put("clientName", client.clientName)
                put("clientVersion", client.clientVersion)
                put("hl", language)
                put("gl", region)
                visitorData?.let { put("visitorData", it) }
                client.extraContext.forEach { (key, value) ->
                    when (value) {
                        is Int -> put(key, value)
                        is Boolean -> put(key, value)
                        else -> put(key, value.toString())
                    }
                }
            }
        }
    }

    /**
     * Search result filters.
     */
    enum class SearchFilter(val params: String) {
        SONGS("EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D"),
        ALBUMS("EgWKAQIYAWoKEAkQAxAEEAkQBQ%3D%3D"),
        ARTISTS("EgWKAQIgAWoKEAkQChAFEAMQBA%3D%3D"),
        PLAYLISTS("EgeKAQQoAEABagoQAxAEEAoQCRAF"),
    }

    /**
     * Some videos have no audio only progressive stream: take the smallest progressive stream
     * that has both audio and video.
     */
    private fun muxedFallback(extractor: StreamExtractor): NewPipeStream? = try {
        extractor.videoStreams
            .filter {
                !it.isVideoOnly && it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP
            }
            .minByOrNull { it.height }
    } catch (e: Exception) {
        Log.e(LOG_TAG, "Failed to get video streams", e)
        null
    }

    companion object {
        private const val LOG_TAG = "YouTubeMusicClient"

        private const val WATCH_URL = "https://www.youtube.com/watch?v="

        @Volatile
        private var newPipeInitialized = false

        @Synchronized
        private fun initNewPipe(okHttpClient: OkHttpClient, language: String, region: String) {
            if (newPipeInitialized) {
                return
            }

            NewPipe.init(
                NewPipeDownloader(okHttpClient),
                Localization(language, region),
                ContentCountry(region),
            )
            newPipeInitialized = true
        }

        private const val HOME_BROWSE_ID = "FEmusic_home"
        private const val CHARTS_BROWSE_ID = "FEmusic_charts"
        private const val NEW_RELEASES_BROWSE_ID = "FEmusic_new_releases"

        private const val STREAM_EXPIRY_MARGIN_MS = 10 * 60 * 1000L
        private const val DEFAULT_STREAM_LIFETIME_MS = 5 * 60 * 60 * 1000L

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
