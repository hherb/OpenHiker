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

package com.openhiker.android.data.repository

import com.openhiker.core.geo.BoundingBox
import com.openhiker.core.model.RegionMetadata
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Tests for [RegionRepository]: the stored region list is read on first use and is never
 * written over when it could not be read (#123).
 *
 * Each "restart" is a new repository on the same folder, as after the app process died.
 */
class RegionRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val regionA = region("region-a", "Innsbruck")
    private val regionB = region("region-b", "Salzburg")

    /** A small region near Innsbruck with the given [id] and [name]. */
    private fun region(id: String, name: String) = RegionMetadata(
        id = id,
        name = name,
        boundingBox = BoundingBox(north = 47.30, south = 47.20, east = 11.45, west = 11.35),
        minZoom = 12,
        maxZoom = 16,
        tileCount = 1500
    )

    /** A new repository on the test folder, as the app has after a restart. */
    private fun repository() = RegionRepository(tempFolder.root)

    /** The stored region list. */
    private val metadataFile get() = File(tempFolder.root, "regions_metadata.json")

    @Test
    fun `save without a prior loadAll keeps the stored regions`() = runTest {
        repository().save(regionA)

        val restarted = repository()
        restarted.save(regionB)

        assertEquals(listOf(regionA, regionB), restarted.regions.value)
        assertEquals(listOf(regionA, regionB), repository().also { it.loadAll() }.regions.value)
    }

    @Test
    fun `rename and delete without a prior loadAll keep the other regions`() = runTest {
        repository().apply { save(regionA); save(regionB) }

        repository().rename("region-a", "Tyrol")
        assertEquals(
            listOf(regionA.copy(name = "Tyrol"), regionB),
            repository().also { it.loadAll() }.regions.value
        )

        repository().delete("region-a")
        assertEquals(listOf(regionB), repository().also { it.loadAll() }.regions.value)
    }

    @Test
    fun `updateTiles changes only the tile counts of a listed region`() = runTest {
        repository().apply { save(regionA); save(regionB); rename("region-a", "Tyrol") }

        repository().updateTiles("region-a", tileCount = 1600, pendingTiles = 7)
        repository().updateTiles("deleted meanwhile", tileCount = 1, pendingTiles = 0)

        assertEquals(
            listOf(regionA.copy(name = "Tyrol", tileCount = 1600, pendingTiles = 7), regionB),
            repository().also { it.loadAll() }.regions.value
        )
    }

    @Test
    fun `updateTiles replaces the tile file of a listed region only`() = runTest {
        val repo = repository().apply { save(regionA) }
        val newFile = File(repo.regionsDirectory, "copy")

        newFile.writeText("more tiles")
        repo.updateTiles("region-a", tileCount = 1600, pendingTiles = 7, newFile = newFile)
        assertEquals("more tiles", File(repo.mbtilesPath("region-a")).readText())
        assertFalse(newFile.exists())

        newFile.writeText("tiles nobody needs")
        repo.updateTiles("deleted meanwhile", tileCount = 1, pendingTiles = 0, newFile = newFile)
        assertFalse(File(repo.mbtilesPath("deleted meanwhile")).exists())
    }

    @Test
    fun `a completion problem lasts until the tiles are updated`() = runTest {
        val repo = repository().apply { save(regionA); save(regionB) }

        repo.reportCompletionProblem("region-a", "The storage is full.")
        repo.reportCompletionProblem("region-b", "The map file is missing.")
        repo.updateTiles("region-a", tileCount = 1600, pendingTiles = 7)

        assertEquals(mapOf("region-b" to "The map file is missing."), repo.completionProblems.value)

        repo.updateTiles("region-b", tileCount = 1600, pendingTiles = 7, problem = "The server is busy.")
        repo.updateTiles("deleted meanwhile", tileCount = 1, pendingTiles = 1, problem = "The server is busy.")
        assertEquals(mapOf("region-b" to "The server is busy."), repo.completionProblems.value)
    }

    @Test
    fun `a tile file that cannot be replaced leaves the counts as they are`() = runTest {
        val repo = repository().apply { save(regionA) }
        val missing = File(repo.regionsDirectory, "missing")

        val error = runCatching { repo.updateTiles("region-a", 1600, 7, newFile = missing) }.exceptionOrNull()

        assertTrue("$error", error is IOException)
        assertEquals(listOf(regionA), repo.regions.value)
    }

    @Test
    fun `an unreadable list is reported and never written over`() = runTest {
        metadataFile.writeText("[{ not json")
        val repo = repository()

        repo.loadAll()
        assertTrue(repo.loadError.value!!.startsWith(RegionRepository.LOAD_FAILED_MESSAGE))

        for (change in listOf<suspend () -> Unit>(
            { repo.save(regionA) },
            { repo.rename("region-a", "Tyrol") },
            { repo.delete("region-a") }
        )) {
            val failure = runCatching { change() }.exceptionOrNull()
            assertTrue("expected an IOException, got $failure", failure is IOException)
        }
        assertEquals("[{ not json", metadataFile.readText())
        assertEquals(emptyList<RegionMetadata>(), repo.regions.value)
    }

    @Test
    fun `a list that reads again after a failure is loaded`() = runTest {
        repository().save(regionA)
        val good = metadataFile.readText()
        metadataFile.writeText("broken")
        val repo = repository()
        repo.loadAll()

        metadataFile.writeText(good)
        repo.loadAll()

        assertNull(repo.loadError.value)
        assertEquals(listOf(regionA), repo.regions.value)
    }

    @Test
    fun `a missing or blank list file is an empty list`() = runTest {
        val repo = repository()
        repo.loadAll()
        assertNull(repo.loadError.value)
        assertEquals(emptyList<RegionMetadata>(), repo.regions.value)

        metadataFile.writeText("")
        repository().save(regionA)
        assertEquals(listOf(regionA), repository().also { it.loadAll() }.regions.value)
    }

    @Test
    fun `the tile lookup reads the list on first use, and a broken one only once`() = runTest {
        repository().save(regionA)
        assertEquals(listOf(regionA), repository().regionsForTileLookup())

        val good = metadataFile.readText()
        metadataFile.writeText("broken")
        val repo = repository()
        assertEquals(emptyList<RegionMetadata>(), repo.regionsForTileLookup())

        // Readable again, but the lookup does not read the file for every tile
        metadataFile.writeText(good)
        assertEquals(emptyList<RegionMetadata>(), repo.regionsForTileLookup())
        repo.loadAll()
        assertEquals(listOf(regionA), repo.regionsForTileLookup())
    }

    @Test
    fun `a failed write keeps the stored list and the in-memory list`() = runTest {
        val repo = repository().apply { save(regionA) }
        // A directory in the temp file's place makes the write fail
        val blocker = File(tempFolder.root, "regions_metadata.json.tmp").apply { mkdir() }

        val failure = runCatching { repo.save(regionB) }.exceptionOrNull()

        assertTrue("expected an IOException, got $failure", failure is IOException)
        assertEquals(listOf(regionA), repo.regions.value)
        blocker.delete()
        assertFalse(metadataFile.readText().contains("region-b"))
        assertEquals(listOf(regionA), repository().also { it.loadAll() }.regions.value)
    }

    @Test
    fun `a list file that cannot be replaced keeps the in-memory list`() = runTest {
        val repo = repository().apply { save(regionA) }
        // A non-empty directory in the list file's place makes the rename fail
        metadataFile.delete()
        File(metadataFile, "blocker").apply { parentFile!!.mkdir(); writeText("x") }

        val failure = runCatching { repo.save(regionB) }.exceptionOrNull()

        assertTrue("expected an IOException, got $failure", failure is IOException)
        assertEquals(listOf(regionA), repo.regions.value)
        assertFalse(File(tempFolder.root, "regions_metadata.json.tmp").exists())
    }

    @Test
    fun `a list file that cannot be opened is reported like an unparseable one`() = runTest {
        metadataFile.mkdir()
        val repo = repository()

        repo.loadAll()

        assertTrue(repo.loadError.value!!.startsWith(RegionRepository.LOAD_FAILED_MESSAGE))
        assertEquals(emptyList<RegionMetadata>(), repo.regionsForTileLookup())
    }

    @Test
    fun `a change after a failed tile lookup reads the list again`() = runTest {
        repository().save(regionA)
        val good = metadataFile.readText()
        metadataFile.writeText("broken")
        val repo = repository()
        assertEquals(emptyList<RegionMetadata>(), repo.regionsForTileLookup())

        metadataFile.writeText(good)
        repo.save(regionB)

        assertNull(repo.loadError.value)
        assertEquals(listOf(regionA, regionB), repo.regions.value)
    }

    @Test
    fun `delete removes the region's files, and keeps them when the list cannot be read`() = runTest {
        repository().save(regionA)
        val good = metadataFile.readText()
        val repo = repository()
        val files = listOf(File(repo.mbtilesPath("region-a")), File(repo.routingDbPath("region-a")))
        files.forEach { it.writeText("tiles") }

        metadataFile.writeText("broken")
        val failure = runCatching { repo.delete("region-a") }.exceptionOrNull()
        assertTrue("expected an IOException, got $failure", failure is IOException)
        assertTrue(files.all { it.exists() })

        metadataFile.writeText(good)
        repo.delete("region-a")
        assertTrue(files.none { it.exists() })
        assertEquals(emptyList<RegionMetadata>(), repository().also { it.loadAll() }.regions.value)
    }

    @Test
    fun `saving a region whose id is listed replaces it`() = runTest {
        val repo = repository().apply { save(regionA); save(regionB) }

        repo.save(regionA.copy(name = "Tyrol"))

        assertEquals(listOf(regionB, regionA.copy(name = "Tyrol")), repo.regions.value)
    }

    @Test
    fun `saves that overlap all end up in the stored list`() = runTest {
        val repo = repository()
        val many = (1..50).map { region("region-$it", "Region $it") }

        many.map { async { repo.save(it) } }.awaitAll()

        assertEquals(many.toSet(), repository().also { it.loadAll() }.regions.value.toSet())
    }
}
