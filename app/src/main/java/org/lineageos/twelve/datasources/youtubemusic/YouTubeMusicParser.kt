/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.twelve.datasources.youtubemusic

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * A parsed YouTube Music entry.
 */
data class YtmItem(
    val kind: Kind,
    val id: String,
    val title: String?,
    val artistName: String? = null,
    val artistId: String? = null,
    val albumTitle: String? = null,
    val albumId: String? = null,
    val durationMs: Long? = null,
    val year: Int? = null,
    val thumbnailUrl: String? = null,
) {
    enum class Kind { SONG, ALBUM, ARTIST, PLAYLIST }
}

/**
 * A titled group of entries (a home carousel, a search shelf, an artist section).
 */
data class YtmShelf(
    val title: String?,
    val items: List<YtmItem>,
)

/**
 * Header of an album, artist or playlist page.
 */
data class YtmHeader(
    val title: String?,
    val artistName: String?,
    val artistId: String?,
    val year: Int?,
    val thumbnailUrl: String?,
)

/**
 * Lenient parser for InnerTube responses.
 *
 * YouTube reshuffles its response layout often, so instead of following exact paths this
 * looks for well known renderer objects anywhere in the tree and reads what it can from them.
 */
object YouTubeMusicParser {
    private val durationRegex = Regex("^\\d{1,2}(:\\d{2}){1,2}$")
    private val yearRegex = Regex("^(19|20)\\d{2}$")
    private val thumbnailSizeRegex = Regex("=w\\d+-h\\d+[^/]*$")

    private val shelfKeys = listOf(
        "musicCarouselShelfRenderer",
        "musicShelfRenderer",
        "musicPlaylistShelfRenderer",
        "gridRenderer",
    )

    private val headerKeys = listOf(
        "musicResponsiveHeaderRenderer",
        "musicDetailHeaderRenderer",
        "musicImmersiveHeaderRenderer",
        "musicVisualHeaderRenderer",
        "musicEditablePlaylistDetailHeaderRenderer",
    )

    /**
     * All the shelves of a page, in order.
     */
    fun parseShelves(root: JsonElement): List<YtmShelf> = buildList {
        walk(root) { key, value ->
            if (key in shelfKeys && value is JsonObject) {
                val items = parseShelfItems(value)
                if (items.isNotEmpty()) {
                    add(YtmShelf(shelfTitle(value), items))
                }
                false // Don't descend into shelves, nested shelves are handled here
            } else {
                true
            }
        }
    }

    /**
     * Every item of a page, regardless of the shelf it's in.
     */
    fun parseAllItems(root: JsonElement) = parseShelves(root).flatMap { it.items }

    fun parseHeader(root: JsonElement): YtmHeader? {
        val header = headerKeys.firstNotNullOfOrNull { findFirstObject(root, it) } ?: return null

        val title = runsText(header["title"])
        val artistRuns = listOfNotNull(
            header["straplineTextOne"],
            header["subtitle"],
        ).flatMap { runs(it) }
        val artistRun = artistRuns.firstOrNull { browseIdOf(it)?.isArtistId() == true }
        val year = artistRuns.mapNotNull { it.text }
            .plus(runs(header["subtitle"]).mapNotNull { it.text })
            .firstOrNull { yearRegex.matches(it.trim()) }
            ?.trim()?.toIntOrNull()

        return YtmHeader(
            title = title,
            artistName = artistRun?.text ?: runsText(header["straplineTextOne"]),
            artistId = artistRun?.let { browseIdOf(it) },
            year = year,
            thumbnailUrl = largestThumbnail(header),
        )
    }

    /**
     * Songs of a "next" (radio / up next) response.
     */
    fun parseQueue(root: JsonElement): List<YtmItem> = buildList {
        walk(root) { key, value ->
            if (key == "playlistPanelVideoRenderer" && value is JsonObject) {
                parsePlaylistPanelVideo(value)?.let { add(it) }
                false
            } else {
                true
            }
        }
    }

    private fun parsePlaylistPanelVideo(item: JsonObject): YtmItem? {
        val videoId = item.str("videoId")
            ?: item.obj("navigationEndpoint")?.obj("watchEndpoint")?.str("videoId")
            ?: return null

        val bylineRuns = runs(item["longBylineText"]).ifEmpty { runs(item["shortBylineText"]) }
        val artistRun = bylineRuns.firstOrNull { browseIdOf(it)?.isArtistId() == true }
        val albumRun = bylineRuns.firstOrNull { browseIdOf(it)?.isAlbumId() == true }
        val year = bylineRuns.mapNotNull { it.text?.trim() }
            .firstOrNull { yearRegex.matches(it) }?.toIntOrNull()

        return YtmItem(
            kind = YtmItem.Kind.SONG,
            id = videoId,
            title = runsText(item["title"]),
            artistName = artistRun?.text ?: bylineRuns.firstOrNull()?.text,
            artistId = artistRun?.let { browseIdOf(it) },
            albumTitle = albumRun?.text,
            albumId = albumRun?.let { browseIdOf(it) },
            durationMs = runsText(item["lengthText"])?.trim()
                ?.takeIf { durationRegex.matches(it) }
                ?.let { parseDuration(it) },
            year = year,
            thumbnailUrl = largestThumbnail(item),
        )
    }

    /**
     * A token to load the next page of a list.
     *
     * @param legacy Whether it goes in the URL (ctoken) rather than in the request body
     */
    data class Continuation(val token: String, val legacy: Boolean)

    /**
     * The continuation of the page's main list, if there's more to load.
     */
    fun continuation(root: JsonElement): Continuation? {
        val list = findFirstObject(root, "sectionListRenderer")
            ?: findFirstObject(root, "sectionListContinuation")
            ?: return null

        // Old style: sectionListRenderer.continuations[].nextContinuationData.continuation
        (list["continuations"] as? JsonArray)
            ?.firstNotNullOfOrNull {
                (it as? JsonObject)?.obj("nextContinuationData")?.str("continuation")
            }
            ?.let { return Continuation(it, true) }

        // New style: last item is a continuationItemRenderer with a continuationCommand
        return (list["contents"] as? JsonArray)
            ?.lastOrNull()
            ?.let { it as? JsonObject }
            ?.obj("continuationItemRenderer")
            ?.let { findFirstObject(it, "continuationCommand") }
            ?.str("token")
            ?.let { Continuation(it, false) }
    }

    /**
     * Visitor data, which should be sent back on following requests.
     */
    fun visitorData(root: JsonElement) = root.obj("responseContext")
        ?.str("visitorData")

    private fun parseShelfItems(shelf: JsonObject): List<YtmItem> {
        val contents = (shelf["contents"] ?: shelf["items"]) as? JsonArray ?: return listOf()

        return contents.mapNotNull { element ->
            val entry = element as? JsonObject ?: return@mapNotNull null

            entry.obj("musicResponsiveListItemRenderer")?.let { parseResponsiveItem(it) }
                ?: entry.obj("musicTwoRowItemRenderer")?.let { parseTwoRowItem(it) }
        }
    }

    private fun shelfTitle(shelf: JsonObject) = runsText(shelf["title"])
        ?: shelf.obj("header")?.let { header ->
            findFirst(header, "title")?.let { runsText(it) }
        }

    /**
     * List rows: songs in search results, album tracks, quick picks.
     */
    private fun parseResponsiveItem(item: JsonObject): YtmItem? {
        val columns = (item["flexColumns"] as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonObject)?.obj("musicResponsiveListItemFlexColumnRenderer")?.get("text")
        }
        val fixedColumns = (item["fixedColumns"] as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonObject)?.obj("musicResponsiveListItemFixedColumnRenderer")?.get("text")
        }

        val title = columns.firstOrNull()?.let { runsText(it) }
        val otherRuns = columns.drop(1).flatMap { runs(it) } + fixedColumns.flatMap { runs(it) }

        val artistRun = otherRuns.firstOrNull { browseIdOf(it)?.isArtistId() == true }
        val albumRun = otherRuns.firstOrNull { browseIdOf(it)?.isAlbumId() == true }
        val durationMs = otherRuns.mapNotNull { it.text?.trim() }
            .firstOrNull { durationRegex.matches(it) }
            ?.let { parseDuration(it) }

        val thumbnail = largestThumbnail(item)

        // Albums, artists and playlists open a page; songs are played from the overlay.
        // Check the page link first: the context menu of those also holds watch endpoints.
        val browseEndpoint = item.obj("navigationEndpoint")?.obj("browseEndpoint")
        val browseId = browseEndpoint?.str("browseId")
        if (browseEndpoint != null && browseId != null) {
            kindOf(browseId, pageTypeOf(browseEndpoint))?.let { kind ->
                return YtmItem(
                    kind = kind,
                    id = browseId,
                    title = title,
                    artistName = artistRun?.text,
                    artistId = artistRun?.let { browseIdOf(it) },
                    year = otherRuns.mapNotNull { it.text?.trim() }
                        .firstOrNull { yearRegex.matches(it) }?.toIntOrNull(),
                    thumbnailUrl = thumbnail,
                )
            }
        }

        val videoId = item.obj("playlistItemData")?.str("videoId")
            ?: item.obj("overlay")?.let { findFirstObject(it, "watchEndpoint") }?.str("videoId")
            ?: columns.firstOrNull()?.let { column ->
                runs(column).firstNotNullOfOrNull {
                    it.navigationEndpoint?.obj("watchEndpoint")?.str("videoId")
                }
            }

        if (videoId != null) {
            // Without a linked artist, the first plain run is usually the artist name. Album
            // tracks have the play count there instead ("14 Mn dinlenme", "1.2M plays"):
            // skip anything that starts with a number.
            val artistName = artistRun?.text ?: otherRuns.firstOrNull {
                val text = it.text?.trim()
                !text.isNullOrEmpty() && text != "•" && !durationRegex.matches(text) &&
                        !text.first().isDigit()
            }?.text

            return YtmItem(
                kind = YtmItem.Kind.SONG,
                id = videoId,
                title = title,
                artistName = artistName,
                artistId = artistRun?.let { browseIdOf(it) },
                albumTitle = albumRun?.text,
                albumId = albumRun?.let { browseIdOf(it) },
                durationMs = durationMs,
                thumbnailUrl = thumbnail,
            )
        }

        return null
    }

    /**
     * Cards: albums, playlists, artists and videos in carousels.
     */
    private fun parseTwoRowItem(item: JsonObject): YtmItem? {
        val title = runsText(item["title"])
        val subtitleRuns = runs(item["subtitle"])
        val artistRun = subtitleRuns.firstOrNull { browseIdOf(it)?.isArtistId() == true }
        val year = subtitleRuns.mapNotNull { it.text?.trim() }
            .firstOrNull { yearRegex.matches(it) }?.toIntOrNull()
        val thumbnail = largestThumbnail(item)

        val navigationEndpoint = item.obj("navigationEndpoint") ?: return null

        navigationEndpoint.obj("watchEndpoint")?.str("videoId")?.let { videoId ->
            return YtmItem(
                kind = YtmItem.Kind.SONG,
                id = videoId,
                title = title,
                artistName = artistRun?.text ?: subtitleRuns.firstOrNull {
                    val text = it.text?.trim()
                    !text.isNullOrEmpty() && text != "•"
                }?.text,
                artistId = artistRun?.let { browseIdOf(it) },
                thumbnailUrl = thumbnail,
            )
        }

        val browseEndpoint = navigationEndpoint.obj("browseEndpoint") ?: return null
        val browseId = browseEndpoint.str("browseId") ?: return null

        return kindOf(browseId, pageTypeOf(browseEndpoint))?.let { kind ->
            YtmItem(
                kind = kind,
                id = browseId,
                title = title,
                artistName = artistRun?.text,
                artistId = artistRun?.let { browseIdOf(it) },
                year = year,
                thumbnailUrl = thumbnail,
            )
        }
    }

    private fun kindOf(browseId: String, pageType: String?) = when {
        pageType?.endsWith("_ALBUM") == true -> YtmItem.Kind.ALBUM
        pageType?.endsWith("_ARTIST") == true -> YtmItem.Kind.ARTIST
        pageType?.endsWith("_PLAYLIST") == true -> YtmItem.Kind.PLAYLIST
        browseId.isAlbumId() -> YtmItem.Kind.ALBUM
        browseId.isArtistId() -> YtmItem.Kind.ARTIST
        browseId.startsWith("VL") -> YtmItem.Kind.PLAYLIST
        else -> null
    }

    private fun pageTypeOf(browseEndpoint: JsonObject) = browseEndpoint
        .obj("browseEndpointContextSupportedConfigs")
        ?.obj("browseEndpointContextMusicConfig")
        ?.str("pageType")

    private fun String.isArtistId() = startsWith("UC")
    private fun String.isAlbumId() = startsWith("MPREb")

    private fun parseDuration(text: String) = text.split(":")
        .mapNotNull { it.toLongOrNull() }
        .fold(0L) { acc, part -> acc * 60 + part } * 1000

    // Runs

    private data class Run(val text: String?, val navigationEndpoint: JsonObject?)

    private fun runs(element: JsonElement?) = ((element as? JsonObject)?.get("runs") as? JsonArray)
        .orEmpty()
        .mapNotNull { it as? JsonObject }
        .map { Run(it.str("text"), it.obj("navigationEndpoint")) }

    private fun runsText(element: JsonElement?): String? {
        val obj = element as? JsonObject ?: return null
        obj.str("simpleText")?.let { return it }
        return runs(obj).mapNotNull { it.text }.joinToString("").takeIf { it.isNotBlank() }
    }

    private fun browseIdOf(run: Run) = run.navigationEndpoint?.obj("browseEndpoint")
        ?.str("browseId")

    // Thumbnails

    /**
     * Pick the biggest thumbnail and ask Google's image server for a sharper version.
     */
    private fun largestThumbnail(root: JsonElement): String? {
        val thumbnails = findFirst(root, "thumbnails") as? JsonArray ?: return null

        val best = thumbnails.mapNotNull { it as? JsonObject }
            .maxByOrNull { it.int("width") ?: 0 }
            ?.str("url")
            ?: return null

        val url = if (best.startsWith("//")) "https:$best" else best

        return when {
            url.contains("googleusercontent.com") || url.contains("ggpht.com") ->
                url.replace(thumbnailSizeRegex, "=w544-h544-l90-rj")

            else -> url
        }
    }

    // JSON helpers

    /**
     * Depth first walk. The visitor returns whether to descend into the value.
     */
    private fun walk(element: JsonElement, visitor: (String?, JsonElement) -> Boolean) {
        when (element) {
            is JsonObject -> element.forEach { (key, value) ->
                if (visitor(key, value)) {
                    walk(value, visitor)
                }
            }

            is JsonArray -> element.forEach { walk(it, visitor) }

            else -> Unit
        }
    }

    private fun findFirst(element: JsonElement, key: String): JsonElement? {
        when (element) {
            is JsonObject -> {
                element[key]?.let { return it }
                element.values.forEach { value ->
                    findFirst(value, key)?.let { return it }
                }
            }

            is JsonArray -> element.forEach { value ->
                findFirst(value, key)?.let { return it }
            }

            else -> Unit
        }
        return null
    }

    private fun findFirstObject(element: JsonElement, key: String) =
        findFirst(element, key) as? JsonObject

    private fun JsonObject.obj(key: String) = this[key] as? JsonObject

    private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String) = str(key)?.toIntOrNull()

    private fun JsonElement.obj(key: String) = (this as? JsonObject)?.obj(key)
}
