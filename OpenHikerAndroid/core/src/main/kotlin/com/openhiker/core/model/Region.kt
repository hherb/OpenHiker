/*
 * OpenHiker - Offline Hiking Navigation
 * Copyright (C) 2024 - 2026 Dr Horst Herb
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.openhiker.core.model

import com.openhiker.core.geo.BoundingBox
import com.openhiker.core.geo.TileCoordinate
import com.openhiker.core.geo.TileRange
import com.openhiker.core.util.FormatUtils
import kotlinx.serialization.Serializable

/**
 * A downloaded map region with its associated metadata.
 *
 * Represents an offline map area stored as an MBTiles file with optional
 * routing data. The [id] is used as the filename stem for both the
 * `.mbtiles` and `.routing.db` files in the regions directory.
 *
 * @property id Unique identifier (UUID string) for this region.
 * @property name User-editable display name.
 * @property boundingBox Geographic extent of the downloaded tiles.
 * @property minZoom Minimum zoom level of downloaded tiles.
 * @property maxZoom Maximum zoom level of downloaded tiles.
 * @property createdAt ISO-8601 timestamp of when the region was downloaded.
 * @property tileCount Number of tiles in the region's file, across all zoom levels.
 * @property fileSizeBytes Size of the MBTiles file on disk.
 * @property hasRoutingData Whether a routing database exists for this region.
 */
@Serializable
data class Region(
    val id: String,
    val name: String,
    val boundingBox: BoundingBox,
    val minZoom: Int,
    val maxZoom: Int,
    val createdAt: String,
    val tileCount: Int,
    val fileSizeBytes: Long,
    val hasRoutingData: Boolean = false
) {
    /** Filename for the MBTiles tile storage file. */
    val mbtilesFilename: String get() = "$id.mbtiles"

    /** Filename for the routing graph database file. */
    val routingDbFilename: String get() = "$id.routing.db"

    /** Zoom level range as an IntRange for iteration. */
    val zoomLevels: IntRange get() = minZoom..maxZoom

    /**
     * Approximate area covered by this region in square kilometres.
     * Delegates to the bounding box area calculation.
     */
    val areaCoveredKm2: Double get() = boundingBox.areaKm2

    /**
     * Human-readable file size string.
     *
     * Delegates to [FormatUtils.formatBytes] for consistent formatting
     * across the entire application.
     *
     * @return Formatted size like "15.2 MB" or "1.3 GB".
     */
    fun fileSizeFormatted(): String = FormatUtils.formatBytes(fileSizeBytes)
}

/**
 * Metadata for a downloaded region, used for persistence and transfer.
 *
 * A lightweight subset of [Region] that can be serialised to JSON for
 * storage in `regions_metadata.json`. Matches the iOS RegionMetadata
 * struct for cross-platform file compatibility.
 *
 * @property id Unique identifier matching the Region and filename stem.
 * @property name User-editable display name.
 * @property boundingBox Geographic extent.
 * @property minZoom Minimum zoom level.
 * @property maxZoom Maximum zoom level.
 * @property tileCount Number of tiles in the region's file, across all zoom levels.
 * @property hasRoutingData Whether a routing database exists.
 * @property pendingTiles How many missing tiles are worth asking the tile server for
 *   again. Tiles it refuses for good are not counted. Null for a region stored before the
 *   app kept this number; use [tilesToFetch].
 */
@Serializable
data class RegionMetadata(
    val id: String,
    val name: String,
    val boundingBox: BoundingBox,
    val minZoom: Int,
    val maxZoom: Int,
    val tileCount: Int,
    val hasRoutingData: Boolean = false,
    val pendingTiles: Int? = null
) {
    /** Zoom level range as an IntRange. */
    val zoomLevels: IntRange get() = minZoom..maxZoom

    /**
     * How many tiles the app still tries to get for this region; 0 if none is left to get.
     * Estimated from the region's size while [pendingTiles] is not known.
     */
    val tilesToFetch: Int get() = pendingTiles ?: missingTiles

    /** How many of the region's tiles its file lacks. */
    private val missingTiles: Int
        get() = (TileRange.estimateTileCount(boundingBox, zoomLevels) - tileCount)
            .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

    /**
     * Tells the user that tiles are missing and whether the app tries to get them, or null if
     * the region has them all.
     */
    val missingTilesNote: String? get() = missingTilesNote(cause = null)

    /**
     * [missingTilesNote] with the reason why the last attempt did not get the tiles (#162).
     *
     * @param cause The reason, as a sentence, or null if it is not known. Left out if the app
     *   does not try again.
     */
    fun missingTilesNote(cause: String?): String? {
        val why = cause?.let { " $it" }.orEmpty()
        return when {
            tilesToFetch == 1 -> "1 map tile is missing.$why OpenHiker keeps trying to get it."
            tilesToFetch > 0 -> "$tilesToFetch map tiles are missing.$why OpenHiker keeps trying to get them."
            missingTiles == 1 -> "1 map tile is missing and cannot be downloaded."
            missingTiles > 0 -> "$missingTiles map tiles are missing and cannot be downloaded."
            else -> null
        }
    }

    /** Every tile the region should have, lowest zoom level first. */
    fun allTiles(): List<TileCoordinate> =
        zoomLevels.flatMap { zoom -> TileRange.fromBoundingBox(boundingBox, zoom).allTiles() }

    /**
     * Checks whether this region could hold a tile, without opening its tile file.
     *
     * True when the tile's zoom level was downloaded and the tile lies inside the
     * tile range the region's bounding box covers at that zoom. The tile can still
     * be missing from the file (a download that failed for that tile), so a true
     * result means "worth asking", not "is there".
     *
     * @param tile The tile coordinate (slippy map convention).
     * @return True if the tile is within this region's zoom levels and extent.
     */
    fun mayContain(tile: TileCoordinate): Boolean =
        tile.z in zoomLevels && TileRange.fromBoundingBox(boundingBox, tile.z).contains(tile)

    /**
     * Checks whether a coordinate falls within this region's bounding box.
     *
     * @param coordinate The geographic coordinate to test.
     * @return True if the coordinate is within the region bounds.
     */
    fun contains(coordinate: Coordinate): Boolean =
        boundingBox.contains(coordinate)

    companion object {
        /**
         * Creates metadata from a full [Region] instance.
         *
         * @param region The region to extract metadata from.
         * @return A [RegionMetadata] with the same identifying fields.
         */
        fun fromRegion(region: Region): RegionMetadata = RegionMetadata(
            id = region.id,
            name = region.name,
            boundingBox = region.boundingBox,
            minZoom = region.minZoom,
            maxZoom = region.maxZoom,
            tileCount = region.tileCount,
            hasRoutingData = region.hasRoutingData
        )
    }
}

/**
 * Progress state for an ongoing region download.
 *
 * Emitted by the tile download service as a StateFlow to update
 * the UI with real-time progress information.
 *
 * @property regionId The UUID of the region being downloaded.
 * @property totalTiles Total tiles to download across all zoom levels.
 * @property downloadedTiles Number of tiles successfully downloaded so far.
 * @property currentZoom The zoom level currently being processed.
 * @property status Current download phase.
 * @property missingTilesReason Once the download is complete: why tiles are missing and
 *   what to do about it, for the user. Null if none is missing.
 */
@Serializable
data class RegionDownloadProgress(
    val regionId: String,
    val totalTiles: Int,
    val downloadedTiles: Int,
    val currentZoom: Int,
    val status: DownloadStatus,
    val missingTilesReason: String? = null
) {
    /** Download progress as a fraction (0.0 to 1.0). */
    val progress: Double
        get() = if (totalTiles > 0) downloadedTiles.toDouble() / totalTiles else 0.0

    /** Whether the download has completed successfully. */
    val isComplete: Boolean get() = status == DownloadStatus.COMPLETED

    /** Whether the download has failed. */
    val hasFailed: Boolean get() = status is DownloadStatus.FAILED

    /**
     * Number of tiles not downloaded. Once the download is complete, these are the
     * tiles that could not be had and are missing from the region.
     */
    val missingTiles: Int get() = totalTiles - downloadedTiles

    /**
     * Once the download is complete: tells the user how many tiles are missing and why,
     * or null if the region has them all.
     */
    val missingTilesNote: String?
        get() = if (missingTiles > 0) {
            listOfNotNull(
                "$missingTiles of $totalTiles map tiles could not be downloaded.",
                missingTilesReason
            ).joinToString(" ")
        } else {
            null
        }
}

/**
 * Status of a region download operation.
 *
 * Tracks the download through multiple phases: tile downloading,
 * OSM data fetching, elevation data, and routing graph construction.
 */
@Serializable
sealed class DownloadStatus {
    @Serializable data object PENDING : DownloadStatus()
    @Serializable data object DOWNLOADING : DownloadStatus()

    /** The tile server asked for a pause; the download goes on when it is over. */
    @Serializable data object WAITING_FOR_SERVER : DownloadStatus()
    @Serializable data object DOWNLOADING_TRAIL_DATA : DownloadStatus()
    @Serializable data object DOWNLOADING_ELEVATION : DownloadStatus()
    @Serializable data object BUILDING_ROUTING_GRAPH : DownloadStatus()
    @Serializable data object COMPLETED : DownloadStatus()
    @Serializable data class FAILED(val message: String) : DownloadStatus()
}
