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

package com.openhiker.android.ui.map

import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import com.openhiker.android.ui.map.MapViewModel.Companion.camera
import org.junit.Assert.assertEquals
import org.junit.Test

/** Tests how the stored map position is read. Other key names would lose it on an app update. */
class SavedCameraTest {

    @Test
    fun `the stored position is read`() {
        val prefs = preferencesOf(
            doublePreferencesKey("lastLatitude") to -30.34,
            doublePreferencesKey("lastLongitude") to 152.71,
            doublePreferencesKey("lastZoom") to 11.5
        )

        assertEquals(CameraState(latitude = -30.34, longitude = 152.71, zoom = 11.5), prefs.camera())
    }

    @Test
    fun `without a stored position it is the default one`() {
        assertEquals(CameraState(), emptyPreferences().camera())
    }
}
