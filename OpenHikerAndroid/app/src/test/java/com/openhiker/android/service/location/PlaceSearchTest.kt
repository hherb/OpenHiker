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

package com.openhiker.android.service.location

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Tests the retries of [findPlaces]. The phone's geocoder is replaced by a function. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaceSearchTest {

    private val dorrigo = Place("Dorrigo NSW, Australia", -30.34, 152.71)

    @Test
    fun `a search that fails is made again after a growing wait`() = runTest {
        var attempts = 0
        val places = findPlaces { if (++attempts < 3) throw IOException("busy") else listOf(dorrigo) }

        assertEquals(listOf(dorrigo), places)
        assertEquals(1000L + 2000L, currentTime)
    }

    @Test
    fun `a search that keeps failing ends with the error`() = runTest {
        var attempts = 0
        val error = runCatching { findPlaces { attempts++; throw IOException("offline") } }.exceptionOrNull()

        assertTrue("$error", error is IOException)
        assertEquals(3, attempts)
    }
}
