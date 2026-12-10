/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.datasources.youtubemusic

import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.ResolvingDataSource
import org.lineageos.twelve.datasources.YouTubeMusicDataSource
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * Turns `ytmstream://audio/<videoId>` playback URIs into real stream URLs when Media3 opens
 * them. Stream URLs expire after a few hours, so they can't be stored in the media items.
 */
@OptIn(UnstableApi::class)
object YouTubeMusicStreamResolver : ResolvingDataSource.Resolver {
    override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
        val uri = dataSpec.uri
        if (uri.scheme != YouTubeMusicDataSource.STREAM_SCHEME) {
            return dataSpec
        }

        val videoId = uri.lastPathSegment
            ?: throw IOException("Invalid YouTube Music stream URI: $uri")

        val stream = YouTubeMusic.client.resolveStreamBlocking(videoId)
            ?: throw IOException(
                YouTubeMusic.client.failureReason(videoId) ?: "No playable stream for $videoId"
            )

        // Request googlevideo the way NewPipe does: POST with a tiny body, a request number and
        // the user agent of the client that got the URL
        return dataSpec.buildUpon()
            .setUri("${stream.url}&rn=${requestNumber.incrementAndGet()}".toUri())
            .setHttpMethod(DataSpec.HTTP_METHOD_POST)
            .setHttpBody(POST_BODY)
            .setHttpRequestHeaders(
                dataSpec.httpRequestHeaders + mapOf(
                    "User-Agent" to stream.userAgent,
                    "TE" to "trailers",
                )
            )
            .build()
    }

    private val requestNumber = AtomicLong(0)

    private val POST_BODY = byteArrayOf(0x78, 0)
}
