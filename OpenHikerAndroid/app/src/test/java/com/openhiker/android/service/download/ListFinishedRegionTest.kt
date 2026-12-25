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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Tests [listFinishedRegion], the last step of a region download: a cancel must not
 * make the download delete the files of a region that is already on the list (#129).
 */
class ListFinishedRegionTest {

    @Test
    fun `a cancel during the save does not reach the download`() = runBlocking {
        var listed = false
        var completed = false
        var cancelSeen = false

        val download = launch(Dispatchers.Default) {
            try {
                listFinishedRegion(
                    // As RegionRepository.save: the list is written on another dispatcher,
                    // and the cancel arrives while that block runs
                    save = {
                        withContext(Dispatchers.IO) {
                            this@launch.cancel()
                            listed = true
                        }
                    },
                    reportCompleted = { completed = true }
                )
            } catch (e: CancellationException) {
                // The download deletes the region's files here
                cancelSeen = true
                throw e
            }
        }
        download.join()

        assertTrue(listed)
        assertTrue(completed)
        assertFalse(cancelSeen)
        assertTrue(download.isCancelled)
    }

    @Test
    fun `a failed save is thrown and the download is not reported as complete`() = runBlocking {
        var completed = false

        val failure = runCatching {
            listFinishedRegion(
                save = { throw IOException("disk full") },
                reportCompleted = { completed = true }
            )
        }.exceptionOrNull()

        assertEquals("disk full", failure?.message)
        assertFalse(completed)
    }
}
