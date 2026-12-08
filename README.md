# NEXLINK — Universal Bidirectional Remote Internet Sharing

NEXLINK enables remote devices to switch between **Internet Provider** and **Internet Receiver** roles across **Android** and **Windows** using WireGuard tunnels, FastAPI WebSocket signaling, RFC 5389 STUN discovery, a dual-port WireGuard UDP relay, and an authenticated userspace TCP+DNS relay fallback for non-rooted Android providers.

---

## 4-Combination Architecture Matrix

| # | Combination | Transport / Forwarding Path | Routing Scope & Status |
|---|---|---|---|
| 1 | **Windows Provider -> Android Receiver** | WireGuard (`wireguard_l3`) over UDP Relay + gVisor NAT (`forwarder.go`) + Android `VpnService` (`GoBackend`) | **Full-device L3 routing** (TCP, UDP, QUIC, DNS). Ready to build & field-test. |
| 2 | **Windows Provider -> Windows Receiver** | WireGuard (`wireguard_l3`) over UDP Relay + Windows `Wintun` L3 adapter (`receiver.go -mode receiver`) | **Full-device L3 routing** (Administrator + `wintun.dll` required). Ready to build & field-test. |
| 3 | **Android Provider -> Windows Receiver** | `userspace_proxy`: Android `AndroidForwarderEngine` (`ConnectivityManager.activeNetwork`) <-> `/ws/tunnel/{code}/{role}` <-> Windows SOCKS5 `127.0.0.1:10808` | **Userspace TCP + remote DNS proxy only.** Browser/CLI apps targeting `127.0.0.1:10808` work without root; full-device Windows/UDP/ICMP routing is **incomplete** (needs `android-wg-gateway` NDK `.so` + `tun2socks`). |
| 4 | **Android Provider -> Android Receiver** | `userspace_proxy`: Android `AndroidForwarderEngine` <-> `/ws/tunnel/{code}/{role}` <-> Android `Socks5RelayBridge` (`127.0.0.1:10808`) | **Userspace TCP + remote DNS proxy only.** In-app Exit IP verifier and SOCKS5-configured clients work without root; system-wide transparent routing and UDP/QUIC are **incomplete** (needs `tun2socks` on receiver + `android-wg-gateway` NDK `.so` on provider). |

---

## Non-Root Android Provider Feasibility & Technical Limitations

Ordinary non-rooted Android devices cannot enable Linux kernel `net.ipv4.ip_forward` or `iptables -t nat -j MASQUERADE`, and Android's `VpnService` (`GoBackend`) captures only the local device's own outbound traffic.

1. **Implemented Pure-Kotlin Solution (`AndroidForwarderEngine.kt`)**:
   - Binds outbound TCP sockets directly to `ConnectivityManager.activeNetwork` (Cellular or Wi-Fi) via `Network.socketFactory`.
   - Resolves domain names remotely on the provider's internet connection and blocks RFC1918/loopback/link-local targets (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `127.0.0.0/8`).
   - **Limitations**:
     - **App Compatibility**: Only applications explicitly configured to use SOCKS5 `127.0.0.1:10808` (or NEXLINK's built-in IP verifier) route through the Android provider—not transparent full-device traffic.
     - **UDP / QUIC / ICMP**: Pure-Kotlin userspace forwarding supports **TCP + remote DNS** only; raw UDP (QUIC/HTTP3, VoIP, gaming) and ICMP (`ping`) are not forwarded.
     - **Full-Device L3 Gap**: Achieving WireGuard L3 forwarding on unrooted Android requires cross-compiling `/android-wg-gateway/gateway.go` into `libnexlink_wg.so` via Go + Android NDK (`gomobile`/`c-shared`) and pairing the receiver with `tun2socks`.

---

## Repository Components

- **`/app` (Android Kotlin + Jetpack Compose)**:
  - **Receiver L3 VPN (`WireGuardManager.kt`)**: `com.wireguard.android:tunnel` (`GoBackend` + `VpnService`), `0.0.0.0/0` routing, DNS (`1.1.1.1`, `8.8.8.8`), MTU `1280`.
  - **Receiver SOCKS5 Bridge (`Socks5RelayBridge.kt`)**: Listens on `127.0.0.1:10808` when connected to a `userspace_proxy` Android provider.
  - **Provider Engine (`AndroidForwarderEngine.kt` + `NexlinkProviderService.kt`)**: Foreground service forwarding TCP+DNS streams over `/ws/tunnel/{code}/provider`.
- **`/backend` (Python + FastAPI)**:
  - `session_manager.py`: Temporary session registry with 6-char codes, `forwarding_mode`, and per-session auth tokens.
  - `udp_relay.py`: Dual-port WireGuard UDP relay with initial handshake buffering.
  - `main.py`: HTTP (`/api/health`, `/api/providers`, `/api/ip`) + WS signaling (`/ws/signal/{client_id}`) + authenticated binary stream relay (`/ws/tunnel/{code}/{role}`).
- **`/windows-provider` (Go Bidirectional Node)**:
  - Supports `-mode provider` (WireGuard + gVisor NAT gateway) and `-mode receiver` (Wintun L3 WireGuard OR local SOCKS5 `127.0.0.1:10808` against Android providers).
- **`/android-wg-gateway`**: Go + gVisor C-shared JNI scaffold for future NDK compilation of full L3 WireGuard forwarding on Android.

---

## 1. Windows PowerShell Commands — Start the FastAPI Backend

```powershell
cd backend
python -m venv .venv
.\.venv\Scripts\Activate.ps1
pip install -r requirements.txt

$env:NEXLINK_PUBLIC_HOST = "<PUBLIC_SERVER_IP_OR_DOMAIN>"
$env:NEXLINK_RELAY_PORT_START = "41000"
$env:NEXLINK_RELAY_PORT_END = "41200"

uvicorn main:app --host 0.0.0.0 --port 8000
```

Verify: open `http://<PUBLIC_SERVER_IP>:8000/api/health`. Open TCP `8000` and UDP `41000-41200` on the host firewall/VPS.

---

## 2. Windows PowerShell Commands — Build & Run Windows Node (Provider or Receiver)

Prerequisites: **Go 1.23+**, active Wi-Fi or Ethernet internet (no SIM card required), and for `-mode receiver` in `wireguard_l3` mode, Administrator PowerShell with `wintun.dll` (`https://www.wintun.net/`) beside `nexlink-gateway.exe`.

```powershell
cd windows-provider
go get golang.zx2c4.com/wireguard@master gvisor.dev/gvisor@go github.com/gorilla/websocket@latest golang.org/x/crypto@latest
go mod tidy
go build -o nexlink-gateway.exe .
```

### Run Windows as Provider (e.g. Shashamane)
```powershell
.\nexlink-gateway.exe -mode provider -server ws://<PUBLIC_SERVER_IP>:8000 -location "Shashamane, ET" -uplink "Wi-Fi"
```
(Or `.\start_gateway.ps1 -ServerWsUrl "ws://<PUBLIC_SERVER_IP>:8000" -Location "Shashamane, ET" -Uplink "Wi-Fi"`.)

### Run Windows as Receiver (e.g. Haramaya)
```powershell
.\nexlink-gateway.exe -mode receiver -code <SESSION_CODE> -server ws://<PUBLIC_SERVER_IP>:8000
```
- If the code belongs to a **Windows Provider**, `nexlink-gateway.exe` brings up the `NexlinkRecv` Wintun L3 tunnel (`10.66.0.2`).
- If the code belongs to an **Android Provider**, it starts local SOCKS5 on `127.0.0.1:10808`. Test from PowerShell:
  ```powershell
  curl.exe --socks5-hostname 127.0.0.1:10808 https://api.ipify.org
  ```

---

## 3. Android APK Build Instructions

### Debug APK
```bash
./gradlew assembleDebug
```
Output: `app/build/outputs/apk/debug/app-debug.apk`

### Signed Release APK
```bash
keytool -genkey -v -keystore my-upload-key.jks -keyalg RSA -keysize 2048 -validity 10000 -alias upload
export KEYSTORE_PATH="$(pwd)/my-upload-key.jks"
export STORE_PASSWORD="<your_store_password>"
export KEY_PASSWORD="<your_key_password>"
./gradlew assembleRelease
```
Output: `app/build/outputs/apk/release/app-release.apk`

---

## 4. End-to-End 2-Device Test Checklist (Shashamane -> Haramaya)

1. [ ] **Backend Ready**: `http://<PUBLIC_SERVER_IP>:8000/api/health` returns `{"status":"ok"}`.
2. [ ] **Baseline Exit IPs Differ**: Verify Provider ISP IP and Receiver ISP IP separately on `https://api.ipify.org`.
3. [ ] **Windows Provider -> Android Receiver**: Start Windows `-mode provider`, approve Android request, accept Android `VpnService` prompt, verify Android `Verify Exit IP` and Chrome match Shashamane IP, confirm `http://192.168.1.1` is blocked.
4. [ ] **Windows Provider -> Windows Receiver**: Start second Windows PC with `-mode receiver -code <CODE>` as Administrator (`wintun.dll` present), approve, verify `Invoke-RestMethod https://api.ipify.org` matches Shashamane IP.
5. [ ] **Android Provider -> Windows Receiver**: Tap **Start Sharing** on Android, run `nexlink-gateway.exe -mode receiver -code <CODE>` on Windows, approve on Android, verify `curl.exe --socks5-hostname 127.0.0.1:10808 https://api.ipify.org` returns the Android phone's Cellular/Wi-Fi IP.
6. [ ] **Android Provider -> Android Receiver**: Start sharing on Provider phone, connect on Receiver phone via **Find**, tap **Verify Exit IP** in Receiver app to confirm it reports the Provider phone's public IP via `127.0.0.1:10808`.
7. [ ] **Clean Teardown**: Disconnect from either device and verify public IP reverts to each device's local ISP IP.
