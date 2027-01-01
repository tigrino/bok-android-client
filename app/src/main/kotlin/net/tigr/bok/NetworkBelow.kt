package net.tigr.bok

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import net.tigr.bok.core.Candidate
import net.tigr.bok.core.Medium
import net.tigr.bok.core.bestNetwork

/** The network below the VPN, or null if there is none. */
fun ConnectivityManager.networkBelow(): Network? {
    activeNetwork?.let { active ->
        return active.takeIf { getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false }
    }
    // With "Block connections without VPN", older versions hide the network even from the app that is the VPN.
    if (Build.VERSION.SDK_INT >= 31) return null
    @Suppress("DEPRECATION")
    val all = allNetworks
    val best = bestNetwork(all.mapNotNull { network -> getNetworkCapabilities(network)?.let { candidate(network, it) } })
    return all.firstOrNull { it.networkHandle == best }
}

private fun candidate(network: Network, capabilities: NetworkCapabilities): Candidate? {
    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
    if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return null
    val medium = when {
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Medium.ETHERNET
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Medium.WIFI
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Medium.MOBILE
        else -> Medium.OTHER
    }
    return Candidate(network.networkHandle, capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), medium)
}
