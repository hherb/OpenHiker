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

import com.openhiker.core.geo.TileCoordinate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Tests reading a tile URL back into server and tile, and telling a file's tile server. */
class TileServerUrlTest {

    private val tile = TileCoordinate(x = 17421, y = 11489, z = 15)

    @Test
    fun `parse reverses build for every server`() {
        for (server in TileServer.ALL) {
            assertEquals(
                server to tile,
                TileServer.parseTileUrl(server.buildTileUrl(tile.x, tile.y, tile.z))
            )
        }
    }

    @Test
    fun `any subdomain of a server is recognised`() {
        assertEquals(
            TileServer.OPEN_TOPO_MAP to tile,
            TileServer.parseTileUrl("https://b.tile.opentopomap.org/15/17421/11489.png")
        )
    }

    @Test
    fun `urls that only resemble a tile url are rejected`() {
        listOf(
            "https://example.com/15/17421/11489.png",
            "https://a.tile.opentopomap.org/15/17421/11489.png?v=2",
            "https://a.tile.opentopomap.org/15/17421/11489@2x.png",
            "https://a.tile.opentopomap.org/15/17421/abc.png",
            "http://a.tile.opentopomap.org/15/17421/11489.png",
            // Not tiles of their zoom level: column past the edge, zoom past the
            // maximum, column too large for an Int
            "https://a.tile.opentopomap.org/1/2/0.png",
            "https://a.tile.opentopomap.org/23/1/1.png",
            "https://a.tile.opentopomap.org/15/99999999999/1.png"
        ).forEach { assertNull(it, TileServer.parseTileUrl(it)) }
    }

    @Test
    fun `only the given servers are matched`() {
        val local = TileServer("t", "T", "http://localhost:8080/{z}/{x}/{y}.png", emptyList(), "")
        val url = "http://localhost:8080/15/17421/11489.png"

        assertEquals(local to tile, TileServer.parseTileUrl(url, listOf(local)))
        assertNull(TileServer.parseTileUrl(url))
    }

    @Test
    fun `server id comes from the key, then the attribution, then the default`() {
        assertEquals("cyclosm", TileServer.idFromMetadata("cyclosm", "© OpenTopoMap"))
        assertEquals(
            "opentopomap",
            TileServer.idFromMetadata(
                null,
                "© OpenStreetMap contributors, SRTM | © OpenTopoMap (CC-BY-SA)"
            )
        )
        assertEquals(
            "cyclosm",
            TileServer.idFromMetadata(null, "© OpenStreetMap contributors, CyclOSM")
        )
        assertEquals("osm", TileServer.idFromMetadata(null, "© OpenStreetMap contributors"))
        assertEquals("opentopomap", TileServer.idFromMetadata(null, null))
    }
}
