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

import com.openhiker.core.geo.TileCoordinate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests [collectTiles], the two-pass loop of a region download: which tiles are
 * written, in which batches, and what happens to tiles that cannot be had.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CollectTilesTest {

    private val tiles = (0 until 151).map { TileCoordinate(x = it, y = 0, z = 8) }
    private val localTiles = tiles.take(3).toSet()
    private val failingTile = tiles.last()

    private val fetched = mutableListOf<TileCoordinate>()
    private val batches = mutableListOf<List<TileCoordinate>>()
    private val storedCounts = mutableListOf<Int>()

    /** Runs [collectTiles] over [tiles] with batches of 40, recording what it does. */
    private suspend fun collect(
        fetchTile: suspend (TileCoordinate) -> ByteArray?
    ): TileCollection = collectTiles(
        tiles = tiles,
        localTile = { if (it in localTiles) byteArrayOf(1) else null },
        fetchTile = fetchTile,
        maxInFlight = 4,
        startIntervalMs = 10,
        batchSize = 40,
        // A copy, because the list is reused after the call
        writeBatch = { batch -> batches += batch.map { it.first } },
        onTileStored = { _, stored -> storedCounts += stored }
    )

    @Test
    fun `every tile that can be had is written once, the last batch included`() = runTest {
        val result = collect { tile ->
            fetched += tile
            delay(100)
            if (tile == failingTile) null else byteArrayOf(2)
        }

        assertEquals(TileCollection(stored = 150, failed = 1), result)
        assertEquals(listOf(40, 40, 40, 30), batches.map { it.size })
        assertEquals((tiles - failingTile).toSet(), batches.flatten().toSet())
        assertEquals(150, batches.flatten().size)
        assertEquals((1..150).toList(), storedCounts)
    }

    @Test
    fun `tiles the device already has are not fetched`() = runTest {
        collect { tile ->
            fetched += tile
            byteArrayOf(2)
        }

        assertEquals((tiles - localTiles).toSet(), fetched.toSet())
        assertEquals(tiles.size - localTiles.size, fetched.size)
    }

    @Test
    fun `nothing is fetched or written after the download is cancelled`() = runTest {
        val job = launch {
            collect { tile ->
                fetched += tile
                delay(1_000)
                byteArrayOf(2)
            }
        }
        advanceTimeBy(2_500)
        job.cancelAndJoin()
        val fetchedAtCancel = fetched.size
        val batchesAtCancel = batches.size

        advanceUntilIdle()

        assertTrue(fetchedAtCancel in 1 until tiles.size)
        assertEquals(fetchedAtCancel, fetched.size)
        assertEquals(batchesAtCancel, batches.size)
    }
}
