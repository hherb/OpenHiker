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

import com.openhiker.core.model.RegionMetadata
import kotlinx.coroutines.flow.StateFlow

/**
 * Abstraction for region metadata operations.
 *
 * The part of [RegionRepository] that ViewModels use, so their tests can run
 * against an in-memory fake. Production code uses [RegionRepository].
 */
interface RegionDataSource {

    /** Observable list of all downloaded region metadata. */
    val regions: StateFlow<List<RegionMetadata>>

    /** File path for a region's MBTiles file. */
    fun mbtilesPath(regionId: String): String

    /** File path for a region's routing database. */
    fun routingDbPath(regionId: String): String

    /**
     * Why the stored region list could not be read. Null if it has not been read yet or
     * the last read worked.
     */
    val loadError: StateFlow<String?>

    /**
     * Why the last attempt did not complete a region, by region id: a problem on this device,
     * such as a full disk, or the missing-tiles note with what the server or the network did
     * (#162) or that a server's pause keeps it from being tried (#166). Shown in place of
     * [RegionMetadata.missingTilesNote].
     */
    val completionProblems: StateFlow<Map<String, String>>

    /**
     * Loads all region metadata from disk into the [regions] StateFlow.
     *
     * Never throws: a failure is published in [loadError].
     */
    suspend fun loadAll()

    /**
     * Saves a new region's metadata and adds it to the in-memory list.
     *
     * @throws java.io.IOException If the stored list cannot be read or written; nothing
     *   is changed then.
     */
    suspend fun save(metadata: RegionMetadata)

    /**
     * Updates the name of an existing region.
     *
     * @throws java.io.IOException As for [save].
     */
    suspend fun rename(regionId: String, newName: String)

    /**
     * Deletes a region: removes metadata, MBTiles file, and routing database.
     *
     * @throws java.io.IOException As for [save]; the region's files are kept then.
     */
    suspend fun delete(regionId: String)
}
