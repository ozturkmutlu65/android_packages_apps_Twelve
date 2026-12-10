/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.utils

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Where the current queue was started from ("Search: …", "Album · …", a home section…), shown
 * under "Now playing", plus the songs added by autoplay.
 */
object PlaybackSource {
    private val _label = MutableStateFlow<String?>(null)
    val label = _label.asStateFlow()

    /**
     * Media IDs appended by "autoplay similar songs".
     */
    private val _autoplayMediaIds = MutableStateFlow<Set<String>>(setOf())
    val autoplayMediaIds = _autoplayMediaIds.asStateFlow()

    private val autoplayLock = Any()

    /**
     * Label for the next playback started without an explicit one, e.g. a search result played
     * from its bottom sheet.
     */
    @Volatile
    private var pending: String? = null

    fun setPending(label: String?) {
        pending = label
    }

    /**
     * A new queue was started.
     */
    fun onPlaybackStarted(label: String?) {
        _label.value = label ?: pending
        pending = null
        synchronized(autoplayLock) {
            _autoplayMediaIds.value = setOf()
        }
    }

    fun onAutoplayAdded(mediaIds: Collection<String>) {
        synchronized(autoplayLock) {
            _autoplayMediaIds.value = _autoplayMediaIds.value + mediaIds
        }
    }
}
