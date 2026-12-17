package com.santa.core.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.core.content.getSystemService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import javax.inject.Inject

interface ConnectivityMonitor {
    val online: Flow<Boolean>
}

/** Whether the phone has any default network. A label for the user: connecting is always tried. */
class AndroidConnectivityMonitor @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : ConnectivityMonitor {
    override val online: Flow<Boolean> = callbackFlow {
        val manager = checkNotNull(context.getSystemService<ConnectivityManager>())
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(true)
            }

            override fun onLost(network: Network) {
                trySend(false)
            }
        }
        trySend(manager.activeNetwork != null)
        manager.registerDefaultNetworkCallback(callback)
        awaitClose { manager.unregisterNetworkCallback(callback) }
    }.distinctUntilChanged()
}
