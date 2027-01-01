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

package com.openhiker.android.ui.regions

import com.openhiker.core.geo.TileRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.maplibre.android.geometry.LatLngBounds

/** Tests [defaultSelection], the area a tap without dragging selects. */
class DefaultSelectionTest {

    @Test
    fun `the middle of the visible map is selected`() {
        val area = defaultSelection(LatLngBounds.from(48.0, 12.0, 47.0, 11.0))

        assertEquals(47.8, area.north, 1e-9)
        assertEquals(47.2, area.south, 1e-9)
        assertEquals(11.8, area.east, 1e-9)
        assertEquals(11.2, area.west, 1e-9)
    }

    /** MapLibre counts on past 180 degrees when the line is in view, as here near Laucala, Fiji. */
    @Test
    fun `an area on one side of 180 degrees can be downloaded with the line in view`() {
        val area = defaultSelection(LatLngBounds.from(-16.5, 180.83, -17.0, 179.83))

        assertEquals(-179.97, area.west, 1e-9)
        assertEquals(-179.37, area.east, 1e-9)
        assertNull(TileRange.downloadProblem(area, 12..16))
    }

    @Test
    fun `an area across 180 degrees is still refused`() {
        val area = defaultSelection(LatLngBounds.from(-16.5, 180.5, -17.0, 179.5))

        assertNotNull(TileRange.downloadProblem(area, 12..16))
    }
}
