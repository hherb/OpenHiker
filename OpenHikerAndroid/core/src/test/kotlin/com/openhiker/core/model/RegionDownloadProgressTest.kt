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

package com.openhiker.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Tests the values [RegionDownloadProgress] derives from its tile counts. */
class RegionDownloadProgressTest {

    /** A finished download that got [downloadedTiles] of 200 tiles. */
    private fun completed(downloadedTiles: Int, reason: String? = null) = RegionDownloadProgress(
        regionId = "r",
        totalTiles = 200,
        downloadedTiles = downloadedTiles,
        currentZoom = 15,
        status = DownloadStatus.COMPLETED,
        missingTilesReason = reason
    )

    @Test
    fun `missing tiles are the ones not downloaded`() {
        assertEquals(3, completed(197).missingTiles)
    }

    @Test
    fun `the note names the count and the reason`() {
        assertEquals(
            "3 of 200 map tiles could not be downloaded. The server is busy.",
            completed(197, "The server is busy.").missingTilesNote
        )
        assertEquals("3 of 200 map tiles could not be downloaded.", completed(197).missingTilesNote)
    }

    @Test
    fun `a complete region has no note`() {
        assertNull(completed(200).missingTilesNote)
    }
}
