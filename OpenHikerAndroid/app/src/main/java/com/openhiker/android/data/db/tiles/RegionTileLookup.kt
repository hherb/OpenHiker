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

package com.openhiker.android.data.db.tiles

import android.util.Log
import com.openhiker.core.geo.TileCoordinate
import com.openhiker.core.model.RegionMetadata
import com.openhiker.core.model.TileServer

private const val TAG = "RegionTileLookup"

/**
 * An opened downloaded region, as [RegionTileLookup] sees it.
 *
 * @property tileServerId Id of the tile server the region's tiles came from.
 * @property read Returns the image data of a tile, or null if the region has no such tile.
 * @property close Releases the region's tile file.
 */
class OpenRegion(
    val tileServerId: String,
    val read: (TileCoordinate) -> ByteArray?,
    val close: () -> Unit
)

/**
 * Opens a region's MBTiles file for [RegionTileLookup].
 *
 * @param mbtilesPath Absolute path of the region's .mbtiles file.
 * @return The opened region, or null (after logging why) if the file is missing or
 *   cannot be opened.
 */
fun openRegionStore(mbtilesPath: String): OpenRegion? {
    val store = TileStore(mbtilesPath)
    return try {
        store.open()
        OpenRegion(
            tileServerId = store.metadata?.tileServerId ?: TileServer.OPEN_TOPO_MAP.id,
            read = { tile ->
                try {
                    store.getTile(tile)
                } catch (_: TileStoreError.TileNotFound) {
                    null
                }
            },
            close = store::close
        )
    } catch (e: TileStoreError) {
        Log.w(TAG, "Region tiles unavailable for lookup: ${e.message}")
        store.close()
        null
    }
}

/**
 * Finds map tiles in the regions the user has already downloaded.
 *
 * This is the first step of the shared tile lookup: before a tile is fetched from a
 * tile server, the downloaded regions of the same server are asked for it.
 *
 * Region files are opened on first use and kept open. Each lookup compares the
 * current region list with the one seen last, so a newly downloaded region is used, a
 * deleted one is closed, and one whose file was replaced by a more complete one is opened
 * again, without anyone having to notify this class.
 *
 * shortcut: a deleted region's file is closed at the next lookup, so its storage is
 * freed only then (or when the app ends); close it from the delete if that matters.
 *
 * @param regions Returns the current list of downloaded regions.
 * @param open Opens a region's tile file; returns null if it cannot be opened.
 */
class RegionTileLookup(
    private val regions: () -> List<RegionMetadata>,
    private val open: (RegionMetadata) -> OpenRegion?
) {
    /** The region list at the previous lookup. */
    private var seenRegions: List<RegionMetadata> = emptyList()

    /** Opened regions by region id. A null value marks a region that failed to open or to read. */
    private val opened = HashMap<String, OpenRegion?>()

    /**
     * Returns a tile from a downloaded region, if one has it.
     *
     * Only regions of the given tile server whose zoom levels and extent cover the
     * tile are read. A region that fails to open or to read is logged, closed and
     * set aside until the region list changes, so the caller falls through to its
     * next source and a damaged file is not read again for every tile. An empty tile
     * counts as missing.
     *
     * @param serverId Id of the tile server the tile is wanted from.
     * @param tile The tile coordinate (slippy map convention).
     * @return The tile image data, or null if no downloaded region supplies it.
     */
    // shortcut: one lookup at a time, so local reads queue behind each other; give each
    // region its own lock if tile loading from regions ever shows up as slow.
    @Synchronized
    fun tile(serverId: String, tile: TileCoordinate): ByteArray? {
        val current = regions()
        if (current != seenRegions) {
            forgetRegionsChangedIn(current)
            seenRegions = current
        }

        for (region in current) {
            if (!region.mayContain(tile)) continue
            if (region.id !in opened) opened[region.id] = open(region)
            val store = opened[region.id] ?: continue
            if (store.tileServerId != serverId) continue

            val data = try {
                store.read(tile)
            } catch (e: Exception) {
                Log.w(TAG, "Reading a tile from region ${region.id} failed, region set aside", e)
                runCatching { store.close() }
                opened[region.id] = null
                null
            }
            if (data != null && data.isNotEmpty()) return data
        }
        return null
    }

    /**
     * Closes the regions that are no longer listed as they were seen last, and forgets
     * failed ones. A region that got more tiles has a new file and new tile counts. A region
     * that could not be opened or read is tried again after the list changes.
     */
    private fun forgetRegionsChangedIn(current: List<RegionMetadata>) {
        val unchangedIds = current.intersect(seenRegions.toSet()).map { it.id }.toSet()
        val iterator = opened.entries.iterator()
        while (iterator.hasNext()) {
            val (id, store) = iterator.next()
            if (store == null || id !in unchangedIds) {
                store?.close?.invoke()
                iterator.remove()
            }
        }
    }
}
