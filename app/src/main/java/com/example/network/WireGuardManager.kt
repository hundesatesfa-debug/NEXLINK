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
 * dual-stack IPv4/IPv6 config generation, and live handshake + rx/tx byte counters.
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

  /**
   * Ephemeral RAM-only private key used strictly in-memory for native WireGuard configuration.
   * Never log or serialize this value.
   */
  internal fun currentPrivateKeyBase64(): String = sessionKeyPair.privateKey.toBase64()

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

  fun readTunnelTelemetry(): Triple<Long, Long, Long> {
    return runCatching {
      val stats = backend.getStatistics(tunnel)
      val latestHandshake =
        stats.peers().maxOfOrNull { key ->
          stats.peer(key)?.latestHandshakeEpochMillis() ?: 0L
        } ?: 0L
      Triple(stats.totalRx(), stats.totalTx(), latestHandshake)
    }.getOrDefault(Triple(0L, 0L, 0L))
  }

  internal fun buildReceiverConfig(grant: TunnelGrant, endpoint: String): Config {
    val ifaceBuilder =
      Interface.Builder()
        .setKeyPair(sessionKeyPair)
        .addAddress(InetNetwork.parse(grant.assignedTunnelIp))
        .setMtu(grant.mtu.coerceIn(1280, 1420))

    if (grant.supportsIpv6 && !grant.assignedTunnelIpv6.isNullOrBlank()) {
      runCatching { InetNetwork.parse(grant.assignedTunnelIpv6) }
        .getOrNull()
        ?.let { ifaceBuilder.addAddress(it) }
    }

    grant.dnsServers.forEach { dns ->
      runCatching { InetAddresses.parse(dns) }
        .getOrNull()
        ?.let { addr: InetAddress -> ifaceBuilder.addDnsServer(addr) }
    }

    val allowedCsv =
      grant.allowedIps
        .ifEmpty {
          if (grant.supportsIpv6) listOf("0.0.0.0/0", "::/0") else listOf("0.0.0.0/0")
        }
        .joinToString(", ")

    val peer =
      Peer.Builder()
        .parsePublicKey(grant.providerWgPubkey)
        .parseEndpoint(endpoint)
        .parseAllowedIPs(allowedCsv)
        .setPersistentKeepalive(15)
        .build()

    return Config.Builder()
      .setInterface(ifaceBuilder.build())
      .addPeer(peer)
      .build()
  }
}
