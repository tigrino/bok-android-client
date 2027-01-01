package net.tigr.bok

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities

/** The network below the VPN, or null if there is none. */
fun ConnectivityManager.networkBelow(): Network? =
    activeNetwork?.takeIf { getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false }
