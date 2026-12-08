package com.example.network

import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import com.wireguard.config.InetAddresses
import com.wireguard.config.InetNetwork
import com.wireguard.config.Interface
import com.wireguard.config.Peer
import com.wireguard.crypto.KeyPair
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Manages genuine WireGuard Curve25519 key generation, GoBackend VpnService tunnel lifecycle,
 * and live WireGuard interface rx/tx byte counters.
 */
class WireGuardManager(private val context: Context) {
  private val backend: GoBackend by lazy { GoBackend(context.applicationContext) }

  private var sessionKeyPair: KeyPair = KeyPair()

  private val _tunnelState = MutableStateFlow(Tunnel.State.DOWN)
  val tunnelState: StateFlow<Tunnel.State> = _tunnelState.asStateFlow()

  private val tunnel =
    object : Tunnel {
      override fun getName(): String = "nexlink0"

      override fun onStateChange(newState: Tunnel.State) {
        _tunnelState.value = newState
      }
    }

  fun rotateKeyPair(): String {
    sessionKeyPair = KeyPair()
    return sessionKeyPair.publicKey.toBase64()
  }

  fun currentPublicKey(): String = sessionKeyPair.publicKey.toBase64()

  fun prepareVpnIntent(): Intent? = VpnService.prepare(context)

  suspend fun startReceiverTunnel(grant: TunnelGrant, preferDirect: Boolean = false): Result<String> =
    withContext(Dispatchers.IO) {
      runCatching {
        val selectedEndpoint =
          if (preferDirect && !grant.providerDirectEndpoint.isNullOrBlank()) {
            grant.providerDirectEndpoint
          } else {
            grant.relayEndpoint
          }

        val config = buildReceiverConfig(grant, selectedEndpoint)
        backend.setState(tunnel, Tunnel.State.UP, config)
        selectedEndpoint
      }
    }

  suspend fun stopTunnel(): Result<Unit> =
    withContext(Dispatchers.IO) {
      runCatching {
        if (_tunnelState.value != Tunnel.State.DOWN) {
          backend.setState(tunnel, Tunnel.State.DOWN, null)
        }
      }
    }

  fun readTunnelTrafficBytes(): Pair<Long, Long> {
    return runCatching {
      val stats = backend.getStatistics(tunnel)
      stats.totalRx() to stats.totalTx()
    }.getOrDefault(0L to 0L)
  }

  internal fun buildReceiverConfig(grant: TunnelGrant, endpoint: String): Config {
    val ifaceBuilder =
      Interface.Builder()
        .setKeyPair(sessionKeyPair)
        .addAddress(InetNetwork.parse(grant.assignedTunnelIp))
        .setMtu(grant.mtu.coerceIn(1280, 1420))

    grant.dnsServers.forEach { dns ->
      runCatching { InetAddresses.parse(dns) }
        .getOrNull()
        ?.let { addr: InetAddress -> ifaceBuilder.addDnsServer(addr) }
    }

    val peer =
      Peer.Builder()
        .parsePublicKey(grant.providerWgPubkey)
        .parseEndpoint(endpoint)
        .parseAllowedIPs("0.0.0.0/0")
        .setPersistentKeepalive(15)
        .build()

    return Config.Builder()
      .setInterface(ifaceBuilder.build())
      .addPeer(peer)
      .build()
  }
}
