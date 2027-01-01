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

package com.openhiker.android.service.download

import android.content.ContextWrapper
import com.openhiker.android.data.repository.RegionRepository
import com.openhiker.android.service.elevation.ElevationDataManager
import com.openhiker.android.service.osm.OSMDataDownloader
import com.openhiker.android.service.routing.RoutingGraphBuilder
import com.openhiker.core.geo.BoundingBox
import com.openhiker.core.model.DownloadStatus
import com.openhiker.core.model.TileServer
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Tests what [TileDownloadService.downloadRegion] refuses before it asks for any tile. */
class DownloadRegionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `an area that is too large is refused and leaves no file`() = runTest {
        val context = ContextWrapper(null)
        val client = OkHttpClient()
        val service = TileDownloadService(
            context,
            client,
            RegionRepository(tempFolder.root),
            OSMDataDownloader(context, client),
            RoutingGraphBuilder(ElevationDataManager(context, client))
        )
        val world = BoundingBox(north = 85.0, south = -85.0, east = 180.0, west = -180.0)

        assertNull(service.downloadRegion("World", world, 0, 9, TileServer.OPEN_TOPO_MAP))

        val status = service.progress.value?.status
        assertTrue("$status", status is DownloadStatus.FAILED && "too large" in status.message)
        assertEquals(emptyList<String>(), tempFolder.root.walk().filter { it.isFile }.map { it.name }.toList())
    }
}
