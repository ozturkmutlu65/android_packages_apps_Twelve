/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.datasources.youtubemusic

/**
 * InnerTube client identity used for YouTube Music metadata requests. Streams are resolved by
 * NewPipe Extractor instead, see [YouTubeMusicClient.resolveStreamBlocking].
 *
 * @param clientName InnerTube client name, sent in the request context
 * @param clientId Numeric client ID, sent as X-YouTube-Client-Name
 * @param clientVersion Client version, sent in the request context and headers
 * @param userAgent User agent used for API requests
 * @param baseUrl InnerTube API base URL
 * @param extraContext Extra fields put in context.client
 */
data class InnerTubeClient(
    val clientName: String,
    val clientId: Int,
    val clientVersion: String,
    val userAgent: String,
    val baseUrl: String,
    val extraContext: Map<String, Any> = mapOf(),
) {
    val isWebRemix get() = clientName == WEB_REMIX.clientName

    companion object {
        private const val MUSIC_API = "https://music.youtube.com/youtubei/v1/"

        /**
         * YouTube Music web client, used for metadata (home, search, browse).
         */
        val WEB_REMIX = InnerTubeClient(
            clientName = "WEB_REMIX",
            clientId = 67,
            clientVersion = "1.20251201.03.00",
            userAgent = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
            baseUrl = MUSIC_API,
        )
    }
}
