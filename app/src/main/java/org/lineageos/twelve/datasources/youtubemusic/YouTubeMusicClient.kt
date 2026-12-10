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
import kotlinx.serialization.json.contentOrNull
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
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Minimal YouTube Music (InnerTube) client. Anonymous, read only.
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

    // Metadata

    suspend fun home() = browse(HOME_BROWSE_ID)

    suspend fun charts() = browse(CHARTS_BROWSE_ID)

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
        when (val result = playerResponse(InnerTubeClient.streamClients.first(), videoId)) {
            is Result.Success -> parseVideoDetails(result.data)?.let {
                Result.Success(it)
            } ?: Result.Failure(Error.NOT_FOUND)

            is Result.Failure -> Result.Failure(result.error)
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

        for (client in InnerTubeClient.streamClients) {
            val response = runCatching {
                executeBlocking(client, "player", playerBody(client, videoId))
            }.onFailure {
                Log.w(LOG_TAG, "Player request failed with ${client.clientName}", it)
            }.getOrNull() ?: continue

            val stream = pickAudioStream(response, client)
            if (stream != null) {
                streamCache[videoId] = stream
                return stream
            }

            val status = (response as? JsonObject)?.obj("playabilityStatus")
            Log.w(
                LOG_TAG,
                "No usable stream from ${client.clientName}: " +
                        "${status?.str("status")} ${status?.str("reason")}"
            )
        }

        return null
    }

    fun invalidateStream(videoId: String) {
        streamCache.remove(videoId)
    }

    private fun pickAudioStream(response: JsonElement, client: InnerTubeClient): Stream? {
        val root = response as? JsonObject ?: return null

        if (root.obj("playabilityStatus")?.str("status") != "OK") {
            return null
        }

        val formats = root.obj("streamingData")?.get("adaptiveFormats") as? JsonArray
            ?: return null

        val best = formats.mapNotNull { it as? JsonObject }
            .filter { it.str("mimeType")?.startsWith("audio/") == true }
            .filter { it.str("url") != null } // Ciphered formats need a JS player, skip them
            .maxWithOrNull(
                compareBy<JsonObject> {
                    // Prefer Opus, it's better at the same bitrate
                    if (it.str("mimeType")?.contains("opus") == true) 1 else 0
                }.thenBy { it.str("bitrate")?.toLongOrNull() ?: 0L }
            ) ?: return null

        val url = best.str("url") ?: return null
        val expire = Uri.parse(url).getQueryParameter("expire")?.toLongOrNull()
            ?.let { it * 1000 }
            ?: (System.currentTimeMillis() + DEFAULT_STREAM_LIFETIME_MS)

        return Stream(
            url = url,
            userAgent = client.userAgent,
            mimeType = best.str("mimeType")?.substringBefore(";"),
            expiresAtMs = expire,
        )
    }

    private fun parseVideoDetails(response: JsonElement): VideoDetails? {
        val details = (response as? JsonObject)?.obj("videoDetails") ?: return null
        val videoId = details.str("videoId") ?: return null

        val thumbnail = (details.obj("thumbnail")?.get("thumbnails") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.maxByOrNull { it.str("width")?.toIntOrNull() ?: 0 }
            ?.str("url")

        return VideoDetails(
            videoId = videoId,
            title = details.str("title"),
            author = details.str("author")?.removeSuffix(" - Topic"),
            channelId = details.str("channelId"),
            durationMs = details.str("lengthSeconds")?.toLongOrNull()?.let { it * 1000 },
            thumbnailUrl = thumbnail,
        )
    }

    // Requests

    private suspend fun playerResponse(
        client: InnerTubeClient,
        videoId: String,
    ): Result<JsonElement, Error> = withContext(Dispatchers.IO) {
        try {
            Result.Success(executeBlocking(client, "player", playerBody(client, videoId)))
        } catch (e: IOException) {
            Log.e(LOG_TAG, "Player request failed", e)
            Result.Failure(Error.IO)
        } catch (e: IllegalArgumentException) {
            Log.e(LOG_TAG, "Invalid player response", e)
            Result.Failure(Error.DESERIALIZATION)
        }
    }

    private fun playerBody(client: InnerTubeClient, videoId: String) = buildJsonObject {
        putContext(client)
        put("videoId", videoId)
        put("contentCheckOk", true)
        put("racyCheckOk", true)
    }

    private suspend fun request(
        client: InnerTubeClient,
        endpoint: String,
        body: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): Result<JsonElement, Error> = withContext(Dispatchers.IO) {
        val json = buildJsonObject {
            putContext(client)
            body()
        }

        try {
            val response = okHttpClient.newCall(buildRequest(client, endpoint, json))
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

    private fun executeBlocking(
        client: InnerTubeClient,
        endpoint: String,
        json: JsonObject,
    ): JsonElement = okHttpClient.newCall(buildRequest(client, endpoint, json)).execute().use {
        if (!it.isSuccessful) {
            throw IOException("$endpoint returned HTTP ${it.code}")
        }
        Json.parseToJsonElement(
            it.body?.string() ?: throw IOException("Empty $endpoint response")
        )
    }

    private fun buildRequest(
        client: InnerTubeClient,
        endpoint: String,
        json: JsonObject,
    ) = Request.Builder()
        .url("${client.baseUrl}$endpoint?prettyPrint=false")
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

    private fun JsonObject.obj(key: String) = this[key] as? JsonObject

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    /**
     * Search result filters.
     */
    enum class SearchFilter(val params: String) {
        SONGS("EgWKAQIIAWoKEAkQBRAKEAMQBA%3D%3D"),
        ALBUMS("EgWKAQIYAWoKEAkQAxAEEAkQBQ%3D%3D"),
        ARTISTS("EgWKAQIgAWoKEAkQChAFEAMQBA%3D%3D"),
        PLAYLISTS("EgeKAQQoAEABagoQAxAEEAoQCRAF"),
    }

    companion object {
        private const val LOG_TAG = "YouTubeMusicClient"

        private const val HOME_BROWSE_ID = "FEmusic_home"
        private const val CHARTS_BROWSE_ID = "FEmusic_charts"

        private const val STREAM_EXPIRY_MARGIN_MS = 10 * 60 * 1000L
        private const val DEFAULT_STREAM_LIFETIME_MS = 5 * 60 * 60 * 1000L

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
