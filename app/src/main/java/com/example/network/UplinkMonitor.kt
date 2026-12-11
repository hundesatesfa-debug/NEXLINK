package com.example.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.TrafficStats
import java.net.Inet6Address
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class UplinkMonitor(context: Context) {
  private val connectivityManager =
    context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

  private val _uplinkInfo = MutableStateFlow(readCurrentUplink())
  val uplinkInfo: StateFlow<UplinkInfo> = _uplinkInfo.asStateFlow()

  private var registered = false

  private val networkCallback =
    object : ConnectivityManager.NetworkCallback() {
      override fun onAvailable(network: Network) {
        updateUplink()
      }

      override fun onCapabilitiesChanged(
        network: Network,
        networkCapabilities: NetworkCapabilities,
      ) {
        updateUplink()
      }

      override fun onLost(network: Network) {
        updateUplink()
      }
    }

  private fun updateUplink() {
    val info = readCurrentUplink()
    _uplinkInfo.value = info
    if (info.isConnected && info.transportType != UplinkType.VPN_OR_OTHER && info.networkHandle > 0L) {
      NativeGateway.setActiveNetworkHandle(info.networkHandle)
    }
  }

  fun start() {
    if (registered) return
    runCatching {
      connectivityManager.registerDefaultNetworkCallback(networkCallback)
      registered = true
    }
    updateUplink()
  }

  fun stop() {
    if (!registered) return
    runCatching { connectivityManager.unregisterNetworkCallback(networkCallback) }
    registered = false
  }

  fun refresh() {
    updateUplink()
  }

  fun activeNetwork(): Network? = connectivityManager.activeNetwork

  fun readCurrentUplink(): UplinkInfo {
    val active = connectivityManager.activeNetwork ?: return UplinkInfo(isConnected = false)
    val caps = connectivityManager.getNetworkCapabilities(active) ?: return UplinkInfo(isConnected = false)
    val props = connectivityManager.getLinkProperties(active)

    val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    val isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    val type =
      when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> UplinkType.ETHERNET
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> UplinkType.WIFI
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> UplinkType.CELLULAR
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> UplinkType.VPN_OR_OTHER
        else -> UplinkType.VPN_OR_OTHER
      }

    val hasGlobalIpv6 =
      props?.linkAddresses?.any { linkAddr ->
        val addr = linkAddr.address
        addr is Inet6Address &&
          !addr.isLinkLocalAddress &&
          !addr.isLoopbackAddress &&
          !addr.isMulticastAddress &&
          !addr.isSiteLocalAddress
      } == true

    val handle = runCatching { active.networkHandle }.getOrDefault(0L)

    return UplinkInfo(
      isConnected = hasInternet,
      isValidatedInternet = isValidated,
      transportType = if (hasInternet) type else UplinkType.NONE,
      interfaceName = props?.interfaceName ?: "auto",
      downstreamKbps = caps.linkDownstreamBandwidthKbps.coerceAtLeast(0),
      upstreamKbps = caps.linkUpstreamBandwidthKbps.coerceAtLeast(0),
      isMetered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
      hasGlobalIpv6 = hasGlobalIpv6,
      networkHandle = handle,
    )
  }

  fun readDeviceTrafficTotals(): Pair<Long, Long> {
    val rx = TrafficStats.getTotalRxBytes().let { if (it == TrafficStats.UNSUPPORTED.toLong()) 0L else it }
    val tx = TrafficStats.getTotalTxBytes().let { if (it == TrafficStats.UNSUPPORTED.toLong()) 0L else it }
    return rx to tx
  }
}
