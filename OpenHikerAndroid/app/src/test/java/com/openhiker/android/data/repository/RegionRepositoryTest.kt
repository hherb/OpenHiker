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

    private fun region(id: String, name: String) = RegionMetadata(
        id = id,
        name = name,
        boundingBox = BoundingBox(north = 47.30, south = 47.20, east = 11.45, west = 11.35),
        minZoom = 12,
        maxZoom = 16,
        tileCount = 1500
    )

    private fun repository() = RegionRepository(tempFolder.root)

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
}
