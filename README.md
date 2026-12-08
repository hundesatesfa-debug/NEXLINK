# NEXLINK — Encrypted Remote Internet Sharing

NEXLINK is a long-distance internet sharing system that routes a remote receiver's internet traffic through a provider's actual internet connection using **WireGuard**, **FastAPI WebSocket signaling**, **RFC 5389 STUN discovery**, and a **dual-port WireGuard UDP relay fallback** for symmetric NAT / CGNAT traversal.

## Repository Architecture

1. **`/app` (Android Kotlin + Jetpack Compose)**
   - **Receiver Tunnel (`WireGuardManager.kt`)**: Integrates `com.wireguard.android:tunnel` (`GoBackend` + Android `VpnService`) with local Curve25519 keypairs, `0.0.0.0/0` routing, DNS (`1.1.1.1`, `8.8.8.8`), and live `GoBackend.getStatistics()` byte counters.
   - **Signaling & Diagnostics (`SignalingClient.kt`, `StunClient.kt`, `PublicIpVerifier.kt`, `UplinkMonitor.kt`)**: Real WebSocket signaling, RFC 5389 STUN NAT probing, real-time `ConnectivityManager` / `TrafficStats` telemetry, and live `https://api.ipify.org` exit IP verification.
   - **Provider Foreground Service (`NexlinkProviderService.kt`)**: Maintains active signaling & session lifecycle cleanly with `foregroundServiceType="specialUse"`.

2. **`/backend` (Python + FastAPI + UDP Relay)**
   - In-memory temporary session manager (`session_manager.py`) — no database, no private key storage, explicit provider approval, session TTL, and disconnect teardown.
   - WebSocket signaling (`main.py`) + isolated per-session WireGuard UDP relay port pairs (`udp_relay.py`).

3. **`/windows-provider` (Go WireGuard Userspace NAT Gateway + Windows PowerShell NAT)**
   - Userspace WireGuard + gVisor IPv4/TCP/UDP forwarder (`main.go`, `netstack_tun.go`, `forwarder.go`, `stun.go`) that forwards receiver internet streams out of the Windows Wi-Fi/Ethernet uplink while blocking RFC1918 local LAN access.
   - `setup_windows_nat.ps1` for kernel-level WireGuard for Windows (`New-NetNat` + firewall LAN isolation).

## Phase 1 Test Guide (Shashamane Windows Provider -> Haramaya Android Receiver)

1. **Start Backend on a public VPS** (open TCP `8000` and UDP `41000-41200`):
   ```bash
   cd backend
   pip install -r requirements.txt
   export NEXLINK_PUBLIC_HOST="<YOUR_VPS_PUBLIC_IP>"
   uvicorn main:app --host 0.0.0.0 --port 8000
   ```
2. **Start Windows Provider Gateway in Shashamane**:
   ```powershell
   cd windows-provider
   go build -o nexlink-gateway.exe .
   .\nexlink-gateway.exe -server ws://<YOUR_VPS_PUBLIC_IP>:8000 -location "Shashamane, ET" -uplink "Wi-Fi"
   ```
3. **Connect from Android Receiver in Haramaya**:
   - Open NEXLINK -> **Network** tab -> set Signaling URL to `http://<YOUR_VPS_PUBLIC_IP>:8000` and tap Save.
   - Open **Find** tab -> enter the 6-character code printed by the Windows gateway (or tap Refresh to discover) -> tap **Request Access**.
   - Approve the request on the Windows gateway console (`y`).
   - Accept Android's VPN permission dialog -> tap **Verify Exit IP** to confirm your public IP now matches the Shashamane Windows PC's public IP.

## Generating a Signed Release APK

1. Generate a release keystore (if you don't already have one):
   ```bash
   keytool -genkey -v -keystore my-upload-key.jks -keyalg RSA -keysize 2048 -validity 10000 -alias upload
   ```
2. Export signing environment variables (used by `app/build.gradle.kts` `release` signingConfig) and build:
   ```bash
   export KEYSTORE_PATH="$(pwd)/my-upload-key.jks"
   export STORE_PASSWORD="<your_store_password>"
   export KEY_PASSWORD="<your_key_password>"
   ./gradlew assembleRelease
   ```
   Or in Android Studio: **Build -> Generate Signed App Bundle / APK -> APK**.

## Known Technical Limitations

- **Unrooted Android as L3 Provider**: Android's SELinux & `netd` prevent non-root apps from enabling `net.ipv4.ip_forward` or `iptables -t nat -j MASQUERADE`. Therefore, unrooted Android devices cannot act as a raw L3 WireGuard internet gateway for other devices; Phase 1 uses the Windows Provider Gateway for full packet forwarding.
