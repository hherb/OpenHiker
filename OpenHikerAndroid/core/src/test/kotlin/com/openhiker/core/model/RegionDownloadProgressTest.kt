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
import org.junit.Test

/** Tests the values [RegionDownloadProgress] derives from its tile counts. */
class RegionDownloadProgressTest {

    @Test
    fun `missing tiles are the ones not downloaded`() {
        val progress = RegionDownloadProgress(
            regionId = "r",
            totalTiles = 200,
            downloadedTiles = 197,
            currentZoom = 15,
            status = DownloadStatus.COMPLETED
        )

        assertEquals(3, progress.missingTiles)
    }
}
