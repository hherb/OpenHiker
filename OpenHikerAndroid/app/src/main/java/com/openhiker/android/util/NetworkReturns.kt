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

package com.openhiker.android.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow

private const val TAG = "NetworkReturns"

/**
 * Reports whether the device has a network that reaches the internet.
 *
 * The flow starts with the current state and then gives a new value each time
 * Android reports a change. It does not complete; stop collecting to stop listening.
 * The one exception is a device without a connectivity service: there the flow
 * completes at once without a value, after logging it.
 *
 * @param context Any context; used to reach the system's connectivity service.
 * @return A flow of `true` (online) and `false` (offline). Values may repeat.
 */
fun onlineStates(context: Context): Flow<Boolean> = callbackFlow {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    if (manager == null) {
        Log.w(TAG, "No connectivity service: network changes will not be reported")
        close()
        return@callbackFlow
    }
    trySend(manager.getNetworkCapabilities(manager.activeNetwork).reachesInternet())

    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            trySend(capabilities.reachesInternet())
        }

        override fun onLost(network: Network) {
            trySend(false)
        }
    }
    manager.registerDefaultNetworkCallback(callback)
    awaitClose { manager.unregisterNetworkCallback(callback) }
}

/** True when Android has confirmed that this network reaches the internet. */
private fun NetworkCapabilities?.reachesInternet(): Boolean =
    this?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

/**
 * Turns a flow of online states into one signal each time the network comes back.
 *
 * The map screens use it to reload their tiles: MapLibre asks for a tile once and
 * does not ask again after a failure, so tiles that failed without a network stay
 * blank until the map is reloaded.
 *
 * @receiver A flow of `true` (online) and `false` (offline), such as [onlineStates].
 * @return A flow that emits once for every change from offline to online. A first
 *   value of `true` gives no signal, because nothing has failed yet.
 */
fun Flow<Boolean>.networkReturns(): Flow<Unit> = flow {
    var wasOnline: Boolean? = null
    collect { online ->
        if (online && wasOnline == false) emit(Unit)
        wasOnline = online
    }
}
