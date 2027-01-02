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

import com.openhiker.core.geo.BoundingBox
import com.openhiker.core.geo.TileCoordinate
import com.openhiker.core.model.RegionMetadata
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Tests [collectTiles], the two-pass loop of a region download: which tiles are
 * written, in which batches, and what happens to tiles that cannot be had.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CollectTilesTest {

    private val tiles = (0 until 151).map { TileCoordinate(x = it, y = 0, z = 8) }
    private val localTiles = tiles.take(3).toSet()
    private val failingTile = tiles.last()
    private val gone = TileFailure("Gone.", "Try later.", mayChange = true)
    private val refused = TileFailure("Refused.", "Give up.", mayChange = false)
    private val busy = TileFailure("Busy.", "Wait.", mayChange = true)
    private val fetchedTile = TileFetch.Tile(byteArrayOf(2))

    private val fetched = mutableListOf<TileCoordinate>()
    private val batches = mutableListOf<List<TileCoordinate>>()
    private val storedCounts = mutableListOf<Int>()

    /** Whether the last [collect] reported that the server ended the requests. */
    private var endedByServer = false

    /** Runs [collectTiles] over [tiles] with batches of 40, recording what it does. */
    private suspend fun collect(
        writeBatch: (List<TileCoordinate>) -> Unit = { batches += it },
        fetchTile: suspend (TileCoordinate) -> TileFetch
    ): TileCollection {
        endedByServer = false
        return collectTiles(
            tiles = tiles,
            localTile = { if (it in localTiles) byteArrayOf(1) else null },
            fetchTile = fetchTile,
            maxInFlight = 4,
            startIntervalMs = 10,
            batchSize = 40,
            // A copy, because the list is reused after the call
            writeBatch = { batch -> writeBatch(batch.map { it.first }) },
            onTileStored = { _, stored -> storedCounts += stored },
            onEndedByServer = { endedByServer = true }
        )
    }

    @Test
    fun `every tile that can be had is written once, the last batch included`() = runTest {
        val result = collect { tile ->
            fetched += tile
            delay(100)
            if (tile == failingTile) TileFetch.Missing(gone) else fetchedTile
        }

        assertEquals(TileCollection(stored = 150, failed = 1, pending = 1, failure = gone), result)
        assertEquals(listOf(40, 40, 40, 30), batches.map { it.size })
        assertEquals((tiles - failingTile).toSet(), batches.flatten().toSet())
        assertEquals(150, batches.flatten().size)
        assertEquals((1..150).toList(), storedCounts)
    }

    @Test
    fun `tiles the device already has are not fetched`() = runTest {
        collect { tile ->
            fetched += tile
            fetchedTile
        }

        assertEquals((tiles - localTiles).toSet(), fetched.toSet())
        assertEquals(tiles.size - localTiles.size, fetched.size)
    }

    @Test
    fun `a complete region has no failure`() = runTest {
        assertEquals(TileCollection(stored = 151, failed = 0, pending = 0, failure = null), collect { fetchedTile })
    }

    @Test
    fun `the most frequent failure is reported and refused tiles are not pending`() = runTest {
        val result = collect { tile ->
            when (tile.x) {
                in 10..12 -> TileFetch.Missing(refused)
                150 -> TileFetch.Missing(gone)
                else -> fetchedTile
            }
        }
        assertEquals(TileCollection(stored = 147, failed = 4, pending = 1, failure = refused), result)
    }

    @Test
    fun `a server that wants no more requests ends the fetching and keeps the tiles so far`() = runTest {
        val result = collect { tile ->
            fetched += tile
            when {
                tile.x < 50 -> fetchedTile
                tile.x < 60 -> TileFetch.Missing(refused)
                else -> TileFetch.Missing(busy, endsDownload = true)
            }
        }
        assertEquals(TileCollection(stored = 50, failed = 101, pending = 91, failure = busy), result)
        assertTrue(endedByServer)
        assertEquals(50, batches.flatten().size)
        assertTrue("${fetched.size} tiles asked for", fetched.size <= 60 - localTiles.size + 4)
    }

    @Test
    fun `a completion that gives way to a download was not ended by the server`() = runTest {
        val result = collect { TileFetch.Missing(INTERRUPTED, endsDownload = true) }
        assertFalse(endedByServer)
        assertNull(result.pendingCause)
    }

    @Test
    fun `a server that ended the requests is reported although the last tiles cannot be written`() = runTest {
        val outcome = runCatching {
            collect(writeBatch = { throw IOException("No space left on device") }) {
                if (it.x < 10) fetchedTile else TileFetch.Missing(busy, endsDownload = true)
            }
        }
        assertTrue(outcome.exceptionOrNull() is IOException)
        assertTrue(endedByServer)
    }

    @Test
    fun `the region list names a reason only if it holds for the pending tiles`() {
        fun collection(failure: TileFailure?) =
            TileCollection(stored = 1, failed = 5, pending = 2, failure = failure)
        assertEquals("Busy.", collection(busy).pendingCause)
        assertNull(collection(refused).pendingCause)
        assertNull(collection(null).pendingCause)
    }

    @Test
    fun `the region list gets the note with the reason and the new number of pending tiles`() {
        val region = RegionMetadata(
            id = "region-a",
            name = "Innsbruck",
            boundingBox = BoundingBox(north = 47.30, south = 47.20, east = 11.45, west = 11.35),
            minZoom = 12,
            maxZoom = 16,
            tileCount = 1500,
            pendingTiles = 9
        )
        fun collection(failure: TileFailure?) =
            TileCollection(stored = 7, failed = 2, pending = 2, failure = failure)
        assertEquals(
            "2 map tiles are missing. Busy. OpenHiker keeps trying to get them.",
            collection(busy).noteWithCause(region)
        )
        assertNull(collection(refused).noteWithCause(region))
    }

    // --- a server that only fails (#145) ---

    @Test
    fun `a server that fails tile after tile is not asked for the rest`() = runTest {
        val result = collect { tile ->
            fetched += tile
            TileFetch.Missing(busy)
        }
        assertEquals(TileCollection(stored = 3, failed = 148, pending = 148, failure = busy), result)
        assertTrue(endedByServer)
        assertEquals(36, fetched.size)
    }

    @Test
    fun `a network that is gone is not a failing server`() = runTest {
        val noAnswer = tileFailure(status = null, retryAfterMs = null)
        val result = collect { tile ->
            fetched += tile
            TileFetch.Missing(noAnswer)
        }
        assertEquals(TileCollection(stored = 3, failed = 148, pending = 148, failure = noAnswer), result)
        assertFalse(endedByServer)
        assertEquals(36, fetched.size)
    }

    @Test
    fun `the last tile alone does not decide whether the server or the network failed`() = runTest {
        val noAnswer = tileFailure(status = null, retryAfterMs = null)
        val lastAsked = (tiles - localTiles)[35]
        val overloaded = collect { TileFetch.Missing(if (it == lastAsked) noAnswer else busy) }
        assertEquals(noAnswer, overloaded.failure)
        assertTrue(endedByServer)

        val offline = collect { TileFetch.Missing(if (it == lastAsked) busy else noAnswer) }
        assertEquals(busy, offline.failure)
        assertFalse(endedByServer)
    }

    @Test
    fun `a server that delivers a tile now and then is asked for all`() = runTest {
        val result = collect { tile ->
            fetched += tile
            if (tile.x % 36 == 0) fetchedTile else TileFetch.Missing(busy)
        }
        assertEquals(148, fetched.size)
        assertEquals(3 + 4, result.stored)
    }

    @Test
    fun `tiles the server refuses for good do not end the fetching`() = runTest {
        collect { tile ->
            fetched += tile
            TileFetch.Missing(refused)
        }
        assertEquals(148, fetched.size)
    }

    @Test
    fun `a refused tile does not show that the server works`() = runTest {
        collect { tile ->
            fetched += tile
            TileFetch.Missing(if (tile.x % 2 == 0) refused else busy)
        }
        // Every other tile from x = 3 on, up to the 36th busy one
        assertEquals(71, fetched.size)
    }

    @Test
    fun `nothing is fetched or written after the download is cancelled`() = runTest {
        val job = launch {
            collect { tile ->
                fetched += tile
                delay(1_000)
                fetchedTile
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
