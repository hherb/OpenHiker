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

import android.content.Context
import android.location.Geocoder
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException

/** Most places a search returns. */
private const val MAX_PLACES = 10

/** How often a search that fails is made, the first time included. */
private const val MAX_ATTEMPTS = 3

/** Wait after the first failed attempt, in milliseconds. It doubles after each further one. */
private const val FIRST_RETRY_DELAY_MS = 1000L

private const val TAG = "PlaceSearch"

/**
 * A place that a search found.
 *
 * @property name Its name and address, for the user.
 * @property latitude Its latitude in degrees.
 * @property longitude Its longitude in degrees.
 */
data class Place(val name: String, val latitude: Double, val longitude: Double)

/**
 * Searches for places by name with the phone's own geocoder, which needs a network. iOS and
 * macOS search with MapKit.
 *
 * @param context Any context.
 * @param query What the user typed, such as "Dorrigo".
 * @return The places found, in the geocoder's order. Empty if there is none.
 * @throws IOException If the search failed, or the phone has no geocoder.
 */
suspend fun findPlaces(context: Context, query: String): List<Place> = withContext(Dispatchers.IO) {
    if (!Geocoder.isPresent()) throw IOException("This phone has no place search.")
    findPlaces {
        // The call that does not block needs Android 13; blocking is fine on this dispatcher
        @Suppress("DEPRECATION")
        Geocoder(context).getFromLocationName(query, MAX_PLACES).orEmpty()
            .filter { it.hasLatitude() && it.hasLongitude() }
            .map { Place(it.getAddressLine(0) ?: it.featureName ?: query, it.latitude, it.longitude) }
    }
}

/**
 * Calls [lookUp] until it works, up to [MAX_ATTEMPTS] times, with a growing wait in between.
 *
 * @param lookUp Makes one search.
 * @throws IOException What the last attempt threw.
 */
internal suspend fun findPlaces(lookUp: () -> List<Place>): List<Place> {
    repeat(MAX_ATTEMPTS - 1) { attempt ->
        try {
            return lookUp()
        } catch (e: IOException) {
            Log.w(TAG, "The place search failed, trying again", e)
            delay(FIRST_RETRY_DELAY_MS shl attempt)
        }
    }
    return lookUp()
}
