/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.datasources.youtubemusic

import java.util.Locale

/**
 * Process wide YouTube Music client, shared by the data source and the playback service so
 * resolved stream URLs are reused.
 */
object YouTubeMusic {
    val language: String = Locale.getDefault().language.ifEmpty { "en" }
    val region: String = Locale.getDefault().country.ifEmpty { "US" }

    val client by lazy { YouTubeMusicClient(language, region) }
}
