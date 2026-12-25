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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.math.abs

/**
 * Configuration for a raster tile server.
 *
 * Defines the URL pattern, subdomain rotation, and attribution for
 * a map tile source. Tile URLs follow the {z}/{x}/{y} convention
 * standard across all major tile servers.
 *
 * @property id Unique identifier for this server (e.g., "opentopomap").
 * @property displayName Human-readable name shown in the tile source selector.
 * @property urlTemplate URL template with {s}, {z}, {x}, {y} placeholders.
 * @property subdomains List of subdomain characters for load balancing (e.g., ["a", "b", "c"]).
 * @property attribution Copyright/attribution text for display on the map.
 * @property tileSize Pixel dimension of each tile (always 256 for raster tiles).
 */
@Serializable
data class TileServer(
    val id: String,
    val displayName: String,
    val urlTemplate: String,
    val subdomains: List<String>,
    val attribution: String,
    val tileSize: Int = TILE_SIZE_PIXELS
) {
    companion object {
        /** Standard raster tile size in pixels. */
        const val TILE_SIZE_PIXELS = 256

        /** Version of the MapLibre style specification that [mapStyleJson] writes. */
        private const val MAP_STYLE_VERSION = 8

        /** OpenTopoMap — topographic contour map with hiking trails. */
        val OPEN_TOPO_MAP = TileServer(
            id = "opentopomap",
            displayName = "OpenTopoMap",
            urlTemplate = "https://{s}.tile.opentopomap.org/{z}/{x}/{y}.png",
            subdomains = listOf("a", "b", "c"),
            attribution = "\u00a9 OpenStreetMap contributors, SRTM | \u00a9 OpenTopoMap (CC-BY-SA)"
        )

        /** CyclOSM — cycling-optimised map with elevation shading. */
        val CYCLOSM = TileServer(
            id = "cyclosm",
            displayName = "CyclOSM",
            urlTemplate = "https://{s}.tile-cyclosm.openstreetmap.fr/cyclosm/{z}/{x}/{y}.png",
            subdomains = listOf("a", "b", "c"),
            attribution = "\u00a9 OpenStreetMap contributors | CyclOSM"
        )

        /** OpenStreetMap Standard — the default OSM rendering. */
        val OSM_STANDARD = TileServer(
            id = "osm",
            displayName = "OpenStreetMap",
            urlTemplate = "https://tile.openstreetmap.org/{z}/{x}/{y}.png",
            subdomains = emptyList(),
            attribution = "\u00a9 OpenStreetMap contributors"
        )

        /** All available tile servers, ordered by preference. */
        val ALL = listOf(OPEN_TOPO_MAP, CYCLOSM, OSM_STANDARD)

        /** Text in an MBTiles `attribution` that identifies OpenTopoMap tiles. */
        private const val ATTRIBUTION_MARK_OPEN_TOPO_MAP = "OpenTopoMap"

        /** Text in an MBTiles `attribution` that identifies CyclOSM tiles. */
        private const val ATTRIBUTION_MARK_CYCLOSM = "CyclOSM"

        /**
         * Finds the tile server and tile coordinate a tile URL points to.
         *
         * The reverse of [buildTileUrl]. Any of a server's subdomains is accepted.
         * The URL must match a server's template exactly: a different scheme, a
         * query string or a `@2x` suffix is not a match. Nor is a tile that does not
         * exist at its zoom level (see [TileCoordinate.isValid]).
         *
         * @param url The URL to examine.
         * @param servers The servers to match against. Defaults to [ALL].
         * @return The server and the tile coordinate, or null if the URL is not a
         *   tile URL of any of the servers.
         */
        fun parseTileUrl(
            url: String,
            servers: List<TileServer> = ALL
        ): Pair<TileServer, TileCoordinate>? {
            for (server in servers) {
                val groups = server.urlRegex.matchEntire(url)?.groups ?: continue
                val x = groups["x"]?.value?.toIntOrNull() ?: continue
                val y = groups["y"]?.value?.toIntOrNull() ?: continue
                val z = groups["z"]?.value?.toIntOrNull() ?: continue
                val tile = TileCoordinate(x = x, y = y, z = z)
                if (tile.isValid) return server to tile
            }
            return null
        }

        /**
         * Works out which tile server the tiles of an MBTiles file came from.
         *
         * New Android downloads record the server id under `tile_server`. Other
         * files do not, so the attribution text decides: the iOS app has always
         * written it, the Android app never did. A file with neither is an old
         * Android download and is taken to be OpenTopoMap, the default source. An
         * attribution that names neither OpenTopoMap nor CyclOSM is taken to be
         * OpenStreetMap Standard.
         *
         * @param tileServerId The file's `tile_server` metadata value, if any.
         * @param attribution The file's `attribution` metadata value, if any.
         * @return The id of the tile server (see [TileServer.id]).
         */
        fun idFromMetadata(tileServerId: String?, attribution: String?): String = when {
            tileServerId != null -> tileServerId
            attribution == null -> OPEN_TOPO_MAP.id
            ATTRIBUTION_MARK_OPEN_TOPO_MAP in attribution -> OPEN_TOPO_MAP.id
            ATTRIBUTION_MARK_CYCLOSM in attribution -> CYCLOSM.id
            else -> OSM_STANDARD.id
        }
    }

    /**
     * [urlTemplate] as a regular expression with named groups `z`, `x` and `y`,
     * for [parseTileUrl]. `{s}` matches any of [subdomains].
     */
    private val urlRegex: Regex by lazy {
        val placeholders = mapOf(
            "{s}" to subdomains.joinToString("|", "(?:", ")") { Regex.escape(it) },
            "{z}" to "(?<z>\\d+)",
            "{x}" to "(?<x>\\d+)",
            "{y}" to "(?<y>\\d+)"
        )
        Regex(
            urlTemplate.split(Regex("(?=\\{[szxy]\\})|(?<=\\{[szxy]\\})"))
                .joinToString("") { placeholders[it] ?: Regex.escape(it) }
        )
    }

    /**
     * Builds the full tile URL for a specific tile coordinate.
     *
     * Uses deterministic subdomain distribution: the subdomain is selected
     * by hashing the tile coordinates to ensure the same tile always maps
     * to the same subdomain. This improves HTTP cache coherence and matches
     * the iOS implementation's subdomain rotation formula.
     *
     * Formula: subdomains[abs(tile.x + tile.y) % subdomains.size]
     *
     * @param x Tile column index.
     * @param y Tile row index (slippy map convention, NOT TMS).
     * @param z Zoom level.
     * @return The fully-qualified URL for the tile image.
     */
    fun buildTileUrl(x: Int, y: Int, z: Int): String {
        var url = urlTemplate
            .replace("{z}", z.toString())
            .replace("{x}", x.toString())
            .replace("{y}", y.toString())

        if (subdomains.isNotEmpty()) {
            val subdomainIndex = abs(x + y) % subdomains.size
            url = url.replace("{s}", subdomains[subdomainIndex])
        }

        return url
    }

    /**
     * Builds the MapLibre style that draws this server's tiles in an online map.
     *
     * The style has one raster source, with one tile URL per subdomain, and one
     * layer that draws it.
     *
     * @param generation A counter that becomes part of the source's name. MapLibre
     *   keeps the tiles of a source for as long as its name stays the same, including
     *   tiles that failed to load, which it does not request again (seen with MapLibre
     *   11.5.2). Passing a new value makes it discard them all and request every
     *   visible tile afresh.
     * @return A complete MapLibre style document as a JSON string.
     */
    fun mapStyleJson(generation: Int = 0): String {
        val sourceId = "$id-$generation"
        val tileUrls = subdomains.map { urlTemplate.replace("{s}", it) }
            .ifEmpty { listOf(urlTemplate) }

        return buildJsonObject {
            put("version", MAP_STYLE_VERSION)
            putJsonObject("sources") {
                putJsonObject(sourceId) {
                    put("type", "raster")
                    putJsonArray("tiles") { tileUrls.forEach { add(it) } }
                    put("tileSize", tileSize)
                    put("attribution", attribution)
                }
            }
            putJsonArray("layers") {
                addJsonObject {
                    put("id", sourceId)
                    put("type", "raster")
                    put("source", sourceId)
                }
            }
        }.toString()
    }
}
