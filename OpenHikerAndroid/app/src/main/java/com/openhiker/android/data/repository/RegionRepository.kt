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

import android.content.Context
import android.util.Log
import com.openhiker.android.util.writeTextAtomically
import com.openhiker.core.model.RegionMetadata
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Repository for managing downloaded map region metadata.
 *
 * Region metadata is persisted as a JSON array in `regions_metadata.json`
 * within the app's internal files directory. MBTiles tile files and routing
 * databases are stored in `regions/` subdirectory.
 *
 * This repository manages the metadata only; tile data is handled by
 * [com.openhiker.android.data.db.tiles.TileStore] and
 * [com.openhiker.android.data.db.tiles.WritableTileStore].
 *
 * The list on disk is read by the first call to [loadAll], [regionsForTileLookup],
 * [save], [rename] or [delete]; reading [regions] alone does not load it. A list that
 * cannot be read is never written over: [save], [rename] and [delete] then throw and
 * leave the file as it is (#123).
 *
 * @param filesDir The app's internal files directory.
 */
@Singleton
class RegionRepository internal constructor(
    private val filesDir: File
) : RegionDataSource {

    /**
     * Hilt constructor: keeps the regions under the app's private files directory.
     *
     * @param context Application context whose `filesDir` holds the region list and files.
     */
    @Inject
    constructor(@ApplicationContext context: Context) : this(context.filesDir)

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    private val _regions = MutableStateFlow<List<RegionMetadata>>(emptyList())

    /**
     * Observable list of all downloaded region metadata. Empty until the first read, and
     * while the list cannot be read (see [loadError]).
     */
    override val regions: StateFlow<List<RegionMetadata>> = _regions.asStateFlow()

    private val _loadError = MutableStateFlow<String?>(null)

    /**
     * Why the region list on disk could not be read. Null if it has not been read yet or
     * the last read worked.
     */
    override val loadError: StateFlow<String?> = _loadError.asStateFlow()

    private val _completionProblems = MutableStateFlow<Map<String, String>>(emptyMap())

    /**
     * See [RegionDataSource.completionProblems] (#150). Kept in memory only: a full disk could
     * not store it, and the app tries again when it is opened.
     */
    override val completionProblems: StateFlow<Map<String, String>> = _completionProblems.asStateFlow()

    /**
     * Keeps why a region could not be completed or was not tried (#166), until the next report
     * or [updateTiles] for it.
     *
     * @param regionId The region UUID.
     * @param problem What the region list shows.
     */
    fun reportCompletionProblem(regionId: String, problem: String) =
        _completionProblems.update { it + (regionId to problem) }

    /** Guards [loaded], the metadata file and every change to [_regions]. */
    private val lock = Any()

    /** True once [_regions] holds the list read from disk; guarded by [lock]. */
    private var loaded = false

    /** Directory for storing region MBTiles and routing database files. */
    val regionsDirectory: File
        get() = File(filesDir, REGIONS_DIR).also { it.mkdirs() }

    /** File path for a region's MBTiles file. */
    override fun mbtilesPath(regionId: String): String =
        File(regionsDirectory, "$regionId.mbtiles").absolutePath

    /** File path for a region's routing database. */
    override fun routingDbPath(regionId: String): String =
        File(regionsDirectory, "$regionId.routing.db").absolutePath

    /**
     * Reads the region list from disk into [regions], unless it is already loaded.
     *
     * Never throws: a list that cannot be read is logged and published in [loadError],
     * and the next call tries again.
     */
    override suspend fun loadAll() {
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                try {
                    loadedList()
                } catch (e: IOException) {
                    // Logged and published in loadError by loadedList
                }
            }
        }
    }

    /**
     * Returns the region list for the tile lookup, reading it from disk on first use.
     *
     * Blocking, for the HTTP threads the lookup runs on. This way the first tile
     * request of a session already finds the downloaded regions. After a failed read
     * it returns an empty list without reading again for every tile; [loadAll] and the
     * next change retry.
     *
     * @return The downloaded regions, or an empty list if they could not be read.
     */
    fun regionsForTileLookup(): List<RegionMetadata> = synchronized(lock) {
        if (!loaded && _loadError.value == null) {
            try {
                loadedList()
            } catch (e: IOException) {
                // Logged and published in loadError by loadedList
            }
        }
        _regions.value
    }

    /**
     * Saves a new region's metadata and adds it to the in-memory list.
     *
     * @param metadata The region metadata to save.
     * @throws IOException If the stored list cannot be read or the new one cannot be
     *   written. The file and the in-memory list are then left unchanged.
     */
    override suspend fun save(metadata: RegionMetadata) = withContext(Dispatchers.IO) {
        update { list -> list.filterNot { it.id == metadata.id } + metadata }
    }

    /**
     * Updates the name of an existing region.
     *
     * @param regionId The region UUID.
     * @param newName The new display name.
     * @throws IOException As for [save].
     */
    override suspend fun rename(regionId: String, newName: String) =
        withContext(Dispatchers.IO) {
            update { list ->
                list.map { region ->
                    if (region.id == regionId) region.copy(name = newName)
                    else region
                }
            }
        }

    /**
     * Records how many tiles a region has after more of them were fetched.
     *
     * This also replaces the region's entry in [completionProblems], or ends it.
     *
     * Only the tile counts of the stored region change, so a rename made meanwhile stays,
     * and a region deleted meanwhile is not listed again.
     *
     * [newFile] takes the place of the region's tile file in one step. So a map that has the
     * old one open goes on reading that, and never meets a half-written one.
     *
     * @param regionId The region UUID.
     * @param tileCount How many tiles the region's file holds now.
     * @param pendingTiles How many missing tiles are worth another try.
     * @param newFile The file with the added tiles, or null if none was added. It is left
     *   where it is if the region is not listed any more.
     * @param problem Why tiles are still missing, for the user, or null if there is nothing to
     *   tell. Not kept for a region that is not listed any more.
     * @throws IOException As for [save], or if the file cannot be replaced.
     */
    suspend fun updateTiles(
        regionId: String,
        tileCount: Int,
        pendingTiles: Int,
        newFile: File? = null,
        problem: String? = null
    ) = withContext(Dispatchers.IO) {
        var isListed = false
        update { list ->
            isListed = list.any { it.id == regionId }
            if (newFile != null && isListed && !newFile.renameTo(File(mbtilesPath(regionId)))) {
                throw IOException("Cannot replace the tile file of region $regionId")
            }
            list.map { region ->
                if (region.id == regionId) {
                    region.copy(tileCount = tileCount, pendingTiles = pendingTiles)
                } else {
                    region
                }
            }
        }
        _completionProblems.update {
            if (problem == null || !isListed) it - regionId else it + (regionId to problem)
        }
    }

    /**
     * Deletes a region: removes metadata, MBTiles file, and routing database.
     *
     * @param regionId The region UUID to delete.
     * @throws IOException As for [save]. The region's files are then kept.
     */
    override suspend fun delete(regionId: String) = withContext(Dispatchers.IO) {
        update { list -> list.filterNot { it.id == regionId } }

        // Delete associated files. No suspension point since the list was written: a
        // cancel in between would leave files that nothing lists.
        if (!File(mbtilesPath(regionId)).delete()) {
            Log.w(TAG, "Failed to delete MBTiles file for region $regionId")
        }
        if (!File(routingDbPath(regionId)).delete()) {
            Log.w(TAG, "Failed to delete routing database for region $regionId")
        }
    }

    /**
     * Applies [change] to the stored list, writes the result and then publishes it.
     *
     * Blocking and not suspending, so a caller cannot be cancelled half-way through.
     *
     * @param change Returns the new list for the current one.
     * @throws IOException If the stored list cannot be read or the new one cannot be
     *   written. Both are logged.
     */
    private fun update(change: (List<RegionMetadata>) -> List<RegionMetadata>) =
        synchronized(lock) {
            val updated = change(loadedList())
            try {
                write(updated)
            } catch (e: IOException) {
                Log.e(TAG, "Cannot write the region list", e)
                throw e
            }
            _regions.value = updated
        }

    /**
     * Returns the region list, reading it from disk the first time; the caller holds [lock].
     *
     * @throws IOException If the file exists but cannot be read or parsed. The reason is
     *   then also logged and published in [loadError].
     */
    private fun loadedList(): List<RegionMetadata> {
        if (loaded) return _regions.value
        val file = File(filesDir, METADATA_FILENAME)
        try {
            // A blank file holds no regions to lose. Versions before #123 wrote the file
            // in place, so a kill mid-write could leave it empty.
            val text = if (file.exists()) file.readText() else ""
            if (file.exists() && text.isBlank()) {
                Log.w(TAG, "Region list ${file.path} is blank, read as an empty list")
            }
            _regions.value = if (text.isBlank()) emptyList() else json.decodeFromString(text)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot read region list ${file.path}", e)
            val message = "$LOAD_FAILED_MESSAGE: ${e.message}"
            _loadError.value = message
            throw IOException(message, e)
        }
        loaded = true
        _loadError.value = null
        return _regions.value
    }

    /**
     * Writes the region list through a temporary file (see [writeTextAtomically]), so a
     * failed write never destroys the stored list; the caller holds [lock].
     *
     * @param metadata The regions to store.
     * @throws IOException If the list cannot be written.
     */
    private fun write(metadata: List<RegionMetadata>) {
        writeTextAtomically(File(filesDir, METADATA_FILENAME), json.encodeToString(metadata))
    }

    companion object {
        /** Start of [loadError] and of the exception a change throws for an unreadable list. */
        internal const val LOAD_FAILED_MESSAGE = "Cannot read the list of downloaded regions"

        private const val TAG = "RegionRepository"
        private const val METADATA_FILENAME = "regions_metadata.json"
        private const val REGIONS_DIR = "regions"
    }
}
