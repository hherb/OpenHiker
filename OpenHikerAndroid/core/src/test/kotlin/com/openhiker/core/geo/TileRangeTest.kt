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

package com.openhiker.core.geo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for [TileRange] tile enumeration and containment. */
class TileRangeTest {

    private val innsbruckBox = BoundingBox(
        north = 47.30,
        south = 47.20,
        east = 11.45,
        west = 11.35
    )

    private val worldBox = BoundingBox(north = 85.0511, south = -85.0511, east = 180.0, west = -180.0)

    @Test
    fun `tileCount matches allTiles size`() {
        val range = TileRange.fromBoundingBox(innsbruckBox, 14)
        assertEquals(range.tileCount, range.allTiles().size.toLong())
    }

    @Test
    fun `tileCount increases with zoom level`() {
        val count12 = TileRange.fromBoundingBox(innsbruckBox, 12).tileCount
        val count14 = TileRange.fromBoundingBox(innsbruckBox, 14).tileCount
        val count16 = TileRange.fromBoundingBox(innsbruckBox, 16).tileCount

        assertTrue("Count at z14 ($count14) > z12 ($count12)", count14 > count12)
        assertTrue("Count at z16 ($count16) > z14 ($count14)", count16 > count14)
    }

    @Test
    fun `allTiles are valid`() {
        val range = TileRange.fromBoundingBox(innsbruckBox, 14)
        assertTrue(range.allTiles().all { it.isValid })
    }

    @Test
    fun `allTiles have correct zoom`() {
        val range = TileRange.fromBoundingBox(innsbruckBox, 14)
        assertTrue(range.allTiles().all { it.z == 14 })
    }

    @Test
    fun `contains returns true for tile in range`() {
        val range = TileRange.fromBoundingBox(innsbruckBox, 14)
        val firstTile = range.allTiles().first()
        assertTrue(range.contains(firstTile))
    }

    @Test
    fun `contains returns false for tile outside range`() {
        val range = TileRange.fromBoundingBox(innsbruckBox, 14)
        assertFalse(range.contains(TileCoordinate(0, 0, 14)))
    }

    @Test
    fun `contains returns false for wrong zoom`() {
        val range = TileRange.fromBoundingBox(innsbruckBox, 14)
        val tile = range.allTiles().first()
        assertFalse(range.contains(TileCoordinate(tile.x, tile.y, 15)))
    }

    @Test
    fun `estimateTileCount sums across zoom levels`() {
        val totalCount = TileRange.estimateTileCount(innsbruckBox, 12..16)
        val sumManual = (12..16).sumOf {
            TileRange.fromBoundingBox(innsbruckBox, it).tileCount
        }
        assertEquals(sumManual, totalCount)
    }

    @Test
    fun `estimateTileCount for typical hiking region is reasonable`() {
        // ~10km x 10km region at zoom 12-16 should be a few thousand tiles
        val count = TileRange.estimateTileCount(innsbruckBox, 12..16)
        assertTrue("Count should be > 100, got $count", count > 100)
        assertTrue("Count should be < 50000, got $count", count < 50000)
    }

    @Test
    fun `estimateTileCount of the whole world does not overflow`() {
        // 4^12 + 4^13 + 4^14 + 4^15 + 4^16
        assertEquals(5_721_030_656L, TileRange.estimateTileCount(worldBox, 12..16))
    }

    @Test
    fun `an area of hiking size can be downloaded`() {
        assertNull(TileRange.downloadProblem(innsbruckBox, 12..16))
    }

    @Test
    fun `the limit counts the tiles of all zoom levels`() {
        // 101,722 tiles at zoom levels 12 to 16, of which 76,032 at level 16
        val box = BoundingBox(north = 47.9, south = 46.8, east = 12.1, west = 10.7)
        assertNull(TileRange.downloadProblem(box, 16..16))
        val problem = TileRange.downloadProblem(box, 12..16)
        assertTrue("$problem", problem!!.contains("too large"))
    }

    @Test
    fun `an area across 180 degrees cannot be downloaded`() {
        // Longitudes as a map returns them: wrapped, or counted on past 180 degrees
        val longitudes = listOf(179.0 to -179.0, 179.0 to 181.0, -181.0 to -179.0)
        for ((west, east) in longitudes) {
            val box = BoundingBox(north = -16.0, south = -17.0, east = east, west = west)
            val problem = TileRange.downloadProblem(box, 12..16)
            assertTrue("$west to $east: $problem", problem.orEmpty().contains("180°"))
        }
    }
}
