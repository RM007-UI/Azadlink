package com.azadlink.vpn.runtime

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet6Address

/** Conservative Android network preflight; live MASQUE validation remains authoritative. */
internal data class NetworkProfile(
    val hasInternet: Boolean,
    val validated: Boolean,
    val hasIpv4Route: Boolean,
    val hasIpv6Route: Boolean,
    val transport: String
) {
    val ipArgument: String
        get() = when {
            hasIpv4Route && hasIpv6Route -> "both"
            hasIpv4Route -> "ipv4"
            hasIpv6Route -> "ipv6"
            else -> "both"
        }

    fun summary(): String = "$transport · " +
        (if (validated) "اینترنت تأییدشده" else if (hasInternet) "اینترنت تأییدنشده" else "وضعیت اینترنت نامشخص") +
        " · IP: $ipArgument"
}

internal object NetworkPreflight {
    fun inspect(context: Context): NetworkProfile {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return NetworkProfile(false, false, true, true, "unknown")
        val network = manager.activeNetwork
            ?: return NetworkProfile(false, false, false, false, "offline")
        val caps = manager.getNetworkCapabilities(network)
        val links = manager.getLinkProperties(network)
        val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val routes = links?.routes.orEmpty().filter { it.isDefaultRoute }
        val hasIpv4 = routes.any { it.destination.address !is Inet6Address }
        val hasIpv6 = routes.any { it.destination.address is Inet6Address }
        val transport = when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "Mobile"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "Ethernet"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true -> "VPN"
            else -> "Other"
        }
        return NetworkProfile(hasInternet, validated, hasIpv4, hasIpv6, transport)
    }
}
