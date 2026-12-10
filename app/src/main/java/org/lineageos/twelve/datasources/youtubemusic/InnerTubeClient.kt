/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.datasources.youtubemusic

/**
 * InnerTube client identities.
 *
 * YouTube changes which clients return directly playable stream URLs from time to time. When
 * playback stops working, updating the versions below (or the order of [streamClients]) is
 * usually all that is needed.
 *
 * @param clientName InnerTube client name, sent in the request context
 * @param clientId Numeric client ID, sent as X-YouTube-Client-Name
 * @param clientVersion Client version, sent in the request context and headers
 * @param userAgent User agent used for API requests and for the media requests that follow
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
        private const val YOUTUBE_API = "https://www.youtube.com/youtubei/v1/"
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

        /**
         * Android VR client. Returns plain stream URLs without signature deciphering.
         */
        val ANDROID_VR = InnerTubeClient(
            clientName = "ANDROID_VR",
            clientId = 28,
            clientVersion = "1.65.10",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.65.10 " +
                    "(Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            baseUrl = YOUTUBE_API,
            extraContext = mapOf(
                "deviceMake" to "Oculus",
                "deviceModel" to "Quest 3",
                "androidSdkVersion" to 32,
                "osName" to "Android",
                "osVersion" to "12L",
            ),
        )

        /**
         * iOS client. Returns plain stream URLs without signature deciphering.
         */
        val IOS = InnerTubeClient(
            clientName = "IOS",
            clientId = 5,
            clientVersion = "20.10.4",
            userAgent = "com.google.ios.youtube/20.10.4 " +
                    "(iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            baseUrl = YOUTUBE_API,
            extraContext = mapOf(
                "deviceMake" to "Apple",
                "deviceModel" to "iPhone16,2",
                "osName" to "iPhone",
                "osVersion" to "18.3.2.22D82",
            ),
        )

        /**
         * Clients tried in order when resolving a stream URL.
         */
        val streamClients = listOf(ANDROID_VR, IOS)
    }
}
