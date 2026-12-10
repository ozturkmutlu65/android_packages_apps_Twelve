/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.datasources.youtubemusic

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The online songs played lately, kept on the device only. The online home page builds its
 * "for you" sections from them, since there's no account to personalize it.
 */
object OnlineHistory {
    data class Entry(
        val videoId: String,
        val title: String?,
        val artistName: String?,
        val albumTitle: String?,
        val thumbnailUrl: String?,
        val durationMs: Long?,
    )

    private const val PREFERENCES_NAME = "online_history"
    private const val KEY_ENTRIES = "entries"
    private const val MAX_ENTRIES = 30

    private var sharedPreferences: SharedPreferences? = null
    private val lock = Any()
    private var entries = listOf<Entry>()

    fun init(context: Context) = synchronized(lock) {
        if (sharedPreferences != null) {
            return@synchronized
        }

        sharedPreferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        entries = load()
    }

    /**
     * Most recent first, no duplicates.
     */
    fun recent(): List<Entry> = synchronized(lock) { entries }

    fun record(entry: Entry) = synchronized(lock) {
        if (entries.firstOrNull()?.videoId == entry.videoId) {
            return@synchronized
        }

        entries = (listOf(entry) + entries.filter { it.videoId != entry.videoId })
            .take(MAX_ENTRIES)
        save()
    }

    private fun load(): List<Entry> = try {
        val array = JSONArray(sharedPreferences?.getString(KEY_ENTRIES, null) ?: "[]")
        (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { obj ->
                obj.optString("id").takeIf { it.isNotEmpty() }?.let { videoId ->
                    Entry(
                        videoId = videoId,
                        title = obj.optStringOrNull("title"),
                        artistName = obj.optStringOrNull("artist"),
                        albumTitle = obj.optStringOrNull("album"),
                        thumbnailUrl = obj.optStringOrNull("thumbnail"),
                        durationMs = obj.optLong("duration", 0L).takeIf { it > 0 },
                    )
                }
            }
        }
    } catch (e: JSONException) {
        listOf()
    }

    private fun save() {
        val array = JSONArray()
        entries.forEach { entry ->
            array.put(
                JSONObject().apply {
                    put("id", entry.videoId)
                    entry.title?.let { put("title", it) }
                    entry.artistName?.let { put("artist", it) }
                    entry.albumTitle?.let { put("album", it) }
                    entry.thumbnailUrl?.let { put("thumbnail", it) }
                    entry.durationMs?.let { put("duration", it) }
                }
            )
        }

        sharedPreferences?.edit()?.putString(KEY_ENTRIES, array.toString())?.apply()
    }

    private fun JSONObject.optStringOrNull(key: String) = when (has(key) && !isNull(key)) {
        true -> optString(key).takeIf { it.isNotEmpty() }
        false -> null
    }
}
