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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests [isServerResting]: whether opening the app may ask the map server for tiles at once (#153). */
class RegionCompletionWorkerTest {

    private val failedAtMs = 5_000L
    private val restMs = RegionCompletionWorker.RETRY_MINUTES * 60_000

    @Test
    fun `a server that did not fail may be asked at once`() {
        assertFalse(isServerResting(failedAtMs = null, nowMs = failedAtMs))
    }

    @Test
    fun `a server that failed is left alone until the retry time is over`() {
        assertTrue(isServerResting(failedAtMs, nowMs = failedAtMs))
        assertTrue(isServerResting(failedAtMs, nowMs = failedAtMs + restMs - 1))
        assertFalse(isServerResting(failedAtMs, nowMs = failedAtMs + restMs))
    }
}
