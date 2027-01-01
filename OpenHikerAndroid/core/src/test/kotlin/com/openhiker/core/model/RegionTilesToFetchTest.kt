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
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Tests which tiles of a region are still to be fetched ([RegionMetadata.tilesToFetch]). */
class RegionTilesToFetchTest {

    /** The whole world at zoom levels 0 and 1, which has 5 tiles. */
    private fun world(tileCount: Int, pendingTiles: Int? = null) = RegionMetadata(
        id = "w",
        name = "World",
        boundingBox = BoundingBox(north = 80.0, south = -80.0, east = 179.0, west = -179.0),
        minZoom = 0,
        maxZoom = 1,
        tileCount = tileCount,
        pendingTiles = pendingTiles
    )

    @Test
    fun `a region has all its tiles`() {
        val tiles = world(5).allTiles()
        assertEquals(5, tiles.size)
        assertEquals(5, tiles.toSet().size)
    }

    @Test
    fun `tiles the server refused are not fetched again`() {
        assertEquals(0, world(tileCount = 3, pendingTiles = 0).tilesToFetch)
        assertEquals(1, world(tileCount = 3, pendingTiles = 1).tilesToFetch)
    }

    @Test
    fun `the note tells how many tiles are missing and whether the app tries to get them`() {
        val keepsTrying = "OpenHiker keeps trying to get"
        assertNull(world(tileCount = 5, pendingTiles = 0).missingTilesNote)
        assertEquals("1 map tile is missing. $keepsTrying it.", world(4, 1).missingTilesNote)
        assertEquals("2 map tiles are missing. $keepsTrying them.", world(3, 2).missingTilesNote)
        assertEquals("1 map tile is missing and cannot be downloaded.", world(4, 0).missingTilesNote)
        assertEquals("2 map tiles are missing and cannot be downloaded.", world(3, 0).missingTilesNote)
    }

    @Test
    fun `the note tells why the last attempt did not get the tiles`() {
        val goesOn = "OpenHiker keeps trying to get"
        assertEquals("1 map tile is missing. Busy. $goesOn it.", world(4, 1).missingTilesNote("Busy."))
        assertEquals("2 map tiles are missing. Busy. $goesOn them.", world(3, 2).missingTilesNote("Busy."))
        assertEquals("1 map tile is missing and cannot be downloaded.", world(4, 0).missingTilesNote("Busy."))
        assertNull(world(tileCount = 5, pendingTiles = 0).missingTilesNote("Busy."))
    }

    @Test
    fun `a region stored before pending tiles were counted misses what its count lacks`() {
        val stored = """{"id":"w","name":"World","boundingBox":{"north":80.0,"south":-80.0,
            "east":179.0,"west":-179.0},"minZoom":0,"maxZoom":1,"tileCount":3}"""
        val region = Json.decodeFromString<RegionMetadata>(stored)
        assertNull(region.pendingTiles)
        assertEquals(2, region.tilesToFetch)
        assertEquals(0, world(tileCount = 5).tilesToFetch)
        assertEquals(0, world(tileCount = 9).tilesToFetch)
    }
}
