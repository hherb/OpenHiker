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
import com.openhiker.android.data.db.tiles.TileStoreError
import com.openhiker.android.data.repository.RegionRepository
import com.openhiker.android.service.elevation.ElevationDataManager
import com.openhiker.android.service.osm.OSMDataDownloader
import com.openhiker.android.service.routing.RoutingGraphBuilder
import com.openhiker.core.geo.BoundingBox
import com.openhiker.core.model.RegionMetadata
import com.openhiker.core.model.TileServer
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Tests what the region list says while a server's pause keeps regions from being completed (#166). */
class CompleteRegionsPauseTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val area = BoundingBox(north = 47.1, south = 47.0, east = 11.1, west = 11.0)

    /** A region with 5 tiles to get, whose tile file does not exist. */
    private fun region(id: String) = RegionMetadata(
        id = id, name = id, boundingBox = area, minZoom = 12, maxZoom = 13, tileCount = 1, pendingTiles = 5
    )

    /**
     * One test for all of it: the pause lasts as long as the test process, because its memory
     * is shared by the whole app and the clock of the Android stubs stands still.
     */
    @Test
    fun `a pause is named in the list but hides no problem on the device`() = runTest {
        val context = ContextWrapper(null)
        val client = OkHttpClient()
        val repository = RegionRepository(tempFolder.root)
        val service = TileDownloadService(
            context,
            client,
            repository,
            OSMDataDownloader(context, client),
            RoutingGraphBuilder(ElevationDataManager(context, client))
        )
        val fileMissing = completionProblem(TileStoreError.FileNotFound(""))
        val pauseNote = "5 map tiles are missing. A map server asked for a pause. OpenHiker keeps trying to get them."
        repository.save(region("without file"))
        assertTrue(service.completeRegions())
        assertEquals(mapOf("without file" to fileMissing), repository.completionProblems.value)

        // The end of a download names the pause at once, here of one that is refused
        repository.save(region("listed"))
        RegionCompletionWorker.serverRest.pause(60_000)
        val world = BoundingBox(north = 85.0, south = -85.0, east = 180.0, west = -180.0)
        assertNull(service.downloadRegion("World", world, 0, 9, TileServer.OPEN_TOPO_MAP))
        val expected = mapOf("without file" to fileMissing, "listed" to pauseNote)
        assertEquals(expected, repository.completionProblems.value)

        // An attempt asks for nothing, names it too, and is to be made again
        repository.save(region("listed later"))
        assertFalse(service.completeRegions())
        assertEquals(expected + ("listed later" to pauseNote), repository.completionProblems.value)
    }
}
