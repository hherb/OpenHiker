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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests [RegionMetadata.mayContain]: which tiles a region can supply. */
class RegionMayContainTest {

    private val region = RegionMetadata(
        id = "r",
        name = "r",
        boundingBox = BoundingBox(north = 47.3, south = 47.2, east = 11.5, west = 11.3),
        minZoom = 12,
        maxZoom = 15,
        tileCount = 0
    )
    private val range = TileRange.fromBoundingBox(region.boundingBox, 14)

    @Test
    fun `corner tiles of the range are contained`() {
        assertTrue(region.mayContain(TileCoordinate(range.minX, range.minY, 14)))
        assertTrue(region.mayContain(TileCoordinate(range.maxX, range.maxY, 14)))
    }

    @Test
    fun `a tile one column or row outside is not contained`() {
        assertFalse(region.mayContain(TileCoordinate(range.minX - 1, range.minY, 14)))
        assertFalse(region.mayContain(TileCoordinate(range.maxX, range.maxY + 1, 14)))
    }

    @Test
    fun `zoom levels outside the region are not contained`() {
        assertFalse(region.mayContain(TileCoordinate.fromLatLon(47.25, 11.4, 11)))
        assertFalse(region.mayContain(TileCoordinate.fromLatLon(47.25, 11.4, 16)))
    }
}
