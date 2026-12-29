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

import com.openhiker.core.geo.BoundingBox
import com.openhiker.core.geo.TileCoordinate
import com.openhiker.core.model.RegionMetadata
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests [RegionTileLookup] with stand-in regions: which regions are opened, read and
 * closed for a tile, and what a failing region does to the lookup.
 */
class RegionTileLookupTest {

    private val bytes = byteArrayOf(1, 2, 3)
    private val inside = TileCoordinate.fromLatLon(47.25, 11.4, 14)

    private val regions = mutableListOf<RegionMetadata>()
    private val sources = mutableMapOf<String, String>()
    private val tiles = mutableMapOf<String, ByteArray?>()
    private val failingReads = mutableSetOf<String>()
    private val unopenable = mutableSetOf<String>()
    private val opens = mutableListOf<String>()
    private val reads = mutableListOf<String>()
    private val closed = mutableListOf<String>()

    private val lookup = RegionTileLookup(
        // A snapshot, not the mutable list: the repository's StateFlow holds a new list
        // after every change and never one that is mutated in place
        regions = { regions.toList() },
        open = { region ->
            opens += region.id
            if (region.id in unopenable) {
                null
            } else {
                OpenRegion(
                    tileServerId = sources[region.id] ?: "opentopomap",
                    read = {
                        reads += region.id
                        if (region.id in failingReads) throw IllegalStateException("disk error")
                        tiles[region.id]
                    },
                    close = { closed += region.id }
                )
            }
        }
    )

    /** A region around Innsbruck, zoom 12 to 15, that contains [inside]. */
    private fun region(id: String) = RegionMetadata(
        id = id,
        name = id,
        boundingBox = BoundingBox(north = 47.3, south = 47.2, east = 11.5, west = 11.3),
        minZoom = 12,
        maxZoom = 15,
        tileCount = 0
    )

    @Test
    fun `a matching region supplies the tile`() {
        regions += region("a")
        tiles["a"] = bytes

        assertArrayEquals(bytes, lookup.tile("opentopomap", inside))
    }

    @Test
    fun `a region of another source is not read`() {
        regions += region("a")
        sources["a"] = "cyclosm"
        tiles["a"] = bytes

        assertNull(lookup.tile("opentopomap", inside))
        assertTrue(reads.isEmpty())
    }

    @Test
    fun `a tile outside the region is not read`() {
        regions += region("a")
        tiles["a"] = bytes

        assertNull(lookup.tile("opentopomap", TileCoordinate.fromLatLon(47.25, 11.4, 16)))
        assertTrue(reads.isEmpty())
    }

    @Test
    fun `an empty tile is a miss`() {
        regions += region("a")
        tiles["a"] = ByteArray(0)

        assertNull(lookup.tile("opentopomap", inside))
    }

    @Test
    fun `a read that throws is a miss and later regions are still tried`() {
        regions += listOf(region("a"), region("b"))
        failingReads += "a"
        tiles["b"] = bytes

        assertArrayEquals(bytes, lookup.tile("opentopomap", inside))
        assertEquals(listOf("a", "b"), reads)
    }

    @Test
    fun `a region whose read throws is closed and not read again`() {
        regions += listOf(region("a"), region("b"))
        failingReads += "a"
        tiles["b"] = bytes
        lookup.tile("opentopomap", inside)

        lookup.tile("opentopomap", inside)

        assertEquals(listOf("a"), closed)
        assertEquals(listOf("a", "b", "b"), reads)
    }

    @Test
    fun `a region that failed is tried again after the region list changes`() {
        regions += region("a")
        unopenable += "a"
        assertNull(lookup.tile("opentopomap", inside))

        unopenable.clear()
        tiles["a"] = bytes
        regions += region("b")

        assertArrayEquals(bytes, lookup.tile("opentopomap", inside))
        assertEquals(2, opens.count { it == "a" })
    }

    @Test
    fun `a missing region file cannot be opened`() {
        assertNull(openRegionStore("/nonexistent/region.mbtiles"))
    }

    @Test
    fun `a region that cannot be opened is skipped and opened only once`() {
        regions += listOf(region("a"), region("b"))
        unopenable += "a"
        tiles["b"] = bytes

        assertArrayEquals(bytes, lookup.tile("opentopomap", inside))
        assertArrayEquals(bytes, lookup.tile("opentopomap", inside))
        assertEquals(1, opens.count { it == "a" })
    }

    @Test
    fun `a region added later is used`() {
        assertNull(lookup.tile("opentopomap", inside))

        regions += region("a")
        tiles["a"] = bytes

        assertArrayEquals(bytes, lookup.tile("opentopomap", inside))
    }

    @Test
    fun `a region that got more tiles is opened again`() {
        regions += listOf(region("a"), region("b"))
        lookup.tile("opentopomap", inside)

        regions[0] = region("a").copy(pendingTiles = 0)
        lookup.tile("opentopomap", inside)

        assertEquals(listOf("a"), closed)
        assertEquals(listOf("a", "b", "a"), opens)
    }

    @Test
    fun `a removed region is closed and no longer read`() {
        regions += region("a")
        tiles["a"] = bytes
        lookup.tile("opentopomap", inside)

        regions.clear()

        assertNull(lookup.tile("opentopomap", inside))
        assertEquals(listOf("a"), closed)
        assertEquals(1, reads.size)
    }
}
