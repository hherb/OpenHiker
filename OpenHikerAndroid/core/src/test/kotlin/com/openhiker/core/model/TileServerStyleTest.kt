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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** Tests for [TileServer.mapStyleJson], the MapLibre style of an online map. */
class TileServerStyleTest {

    /** Parses a style and returns its only source as (name, definition). */
    private fun onlySource(styleJson: String): Pair<String, JsonObject> {
        val sources = Json.parseToJsonElement(styleJson).jsonObject.getValue("sources").jsonObject
        assertEquals(1, sources.size)
        return sources.entries.single().let { it.key to it.value.jsonObject }
    }

    @Test
    fun `the style lists one tile url per subdomain`() {
        val (_, source) = onlySource(TileServer.OPEN_TOPO_MAP.mapStyleJson())

        assertEquals(
            listOf(
                "https://a.tile.opentopomap.org/{z}/{x}/{y}.png",
                "https://b.tile.opentopomap.org/{z}/{x}/{y}.png",
                "https://c.tile.opentopomap.org/{z}/{x}/{y}.png"
            ),
            source.getValue("tiles").jsonArray.map { it.jsonPrimitive.content }
        )
        assertEquals("raster", source.getValue("type").jsonPrimitive.content)
        assertEquals(TileServer.TILE_SIZE_PIXELS, source.getValue("tileSize").jsonPrimitive.int)
        assertEquals(
            TileServer.OPEN_TOPO_MAP.attribution,
            source.getValue("attribution").jsonPrimitive.content
        )
    }

    @Test
    fun `a server without subdomains gets its single url`() {
        val (_, source) = onlySource(TileServer.OSM_STANDARD.mapStyleJson())

        assertEquals(
            listOf("https://tile.openstreetmap.org/{z}/{x}/{y}.png"),
            source.getValue("tiles").jsonArray.map { it.jsonPrimitive.content }
        )
    }

    @Test
    fun `every tile url of every server is one the tile client recognises`() {
        for (server in TileServer.ALL) {
            val (_, source) = onlySource(server.mapStyleJson())
            for (template in source.getValue("tiles").jsonArray.map { it.jsonPrimitive.content }) {
                val url = template.replace("{z}", "12").replace("{x}", "5").replace("{y}", "7")
                assertNotNull("$url is not recognised", TileServer.parseTileUrl(url))
            }
        }
    }

    @Test
    fun `the single layer draws the single source`() {
        val style = Json.parseToJsonElement(TileServer.CYCLOSM.mapStyleJson(3)).jsonObject
        val (sourceName, _) = onlySource(style.toString())
        val layer = style.getValue("layers").jsonArray.single().jsonObject

        assertEquals(sourceName, layer.getValue("source").jsonPrimitive.content)
        assertEquals("raster", layer.getValue("type").jsonPrimitive.content)
        assertEquals(8, style.getValue("version").jsonPrimitive.int)
    }

    @Test
    fun `each generation names its source differently`() {
        val (first, _) = onlySource(TileServer.OPEN_TOPO_MAP.mapStyleJson(0))
        val (second, _) = onlySource(TileServer.OPEN_TOPO_MAP.mapStyleJson(1))

        assertNotEquals(first, second)
    }
}
