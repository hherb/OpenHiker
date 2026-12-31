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

import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteFullException
import com.openhiker.android.data.db.tiles.TileStoreError
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/**
 * Tests [completionProblem]: what the region list says when a problem on the device keeps a
 * region from being completed (#150). The texts are Apple's (`RegionCompleter.problem`).
 */
class CompletionProblemTest {

    @Test
    fun `a full disk asks for free space`() {
        val text = "The missing map tiles cannot be added because the storage is full. " +
            "Free some space, and OpenHiker tries again."
        val noSpace = IOException("write failed: ENOSPC (No space left on device)")

        assertEquals(text, completionProblem(noSpace))
        assertEquals(text, completionProblem(IOException("copy failed", noSpace)))
        assertEquals(text, completionProblem(SQLiteFullException()))
        assertEquals(text, completionProblem(TileStoreError.DatabaseError("full", SQLiteFullException())))
    }

    @Test
    fun `a missing or damaged file asks for a new download`() {
        val whatToDo = "Delete the region and download it again."
        assertEquals(
            "The map file of this region is missing. $whatToDo",
            completionProblem(TileStoreError.FileNotFound("a.mbtiles"))
        )

        val damaged = "The map file of this region is damaged. $whatToDo"
        assertEquals(damaged, completionProblem(SQLiteDatabaseCorruptException()))
        assertEquals(
            damaged, completionProblem(TileStoreError.DatabaseError("malformed", SQLiteDatabaseCorruptException()))
        )
        // An empty file is a database without tables
        assertEquals(
            damaged, completionProblem(TileStoreError.DatabaseError("no such table: metadata (code 1 SQLITE_ERROR)"))
        )
    }

    @Test
    fun `any other problem is named and does not ask to delete the region`() {
        assertEquals(
            "The missing map tiles could not be added. OpenHiker tries again later. (disk I/O error)",
            completionProblem(IOException("disk I/O error"))
        )
    }
}
