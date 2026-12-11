# NEXLINK — Universal Bidirectional Remote Internet Sharing

NEXLINK enables devices in different cities or networks to switch between **Internet Provider** and **Internet Receiver** roles across **Android** and **Windows** using full-device **WireGuard Layer 3** encrypted tunnels (`Curve25519` + `ChaCha20-Poly1305`), **gVisor** virtual userspace NAT (TCP, UDP, QUIC/HTTP3, DNS, dual-stack IPv4/IPv6), FastAPI WebSocket signaling, STUN discovery, and a dual-port WireGuard UDP relay.

---

## 4-Combination Architecture Matrix

| # | Combination | Transport / Forwarding Path | Routing Scope |
|---|---|---|---|
| 1 | **Android Provider -> Android Receiver** | Native `libnexlink_wg.so` (`wireguard-go` + gVisor L3 NAT bound to `activeNetwork`) <-> UDP Relay / STUN <-> Android `VpnService` (`GoBackend`) | **Full-device L3 routing** (TCP, UDP, QUIC/HTTP3, DNS, IPv4/IPv6, up to 5 concurrent receivers) without root. |
| 2 | **Android Provider -> Windows Receiver** | Native `libnexlink_wg.so` (`wireguard-go` + gVisor L3 NAT) <-> UDP Relay / STUN <-> Windows `Wintun` L3 adapter | **Full-device L3 routing** (Desktop GUI triggers UAC + auto-installs `wintun.dll`). |
| 3 | **Windows Provider -> Android Receiver** | Windows `wireguard-go` + gVisor L3 NAT (`forwarder.go`) <-> UDP Relay / STUN <-> Android `VpnService` (`GoBackend`) | **Full-device L3 routing** (TCP, UDP, QUIC/HTTP3, DNS, IPv4/IPv6, up to 5 concurrent receivers). |
| 4 | **Windows Provider -> Windows Receiver** | Windows `forwarder.go` <-> UDP Relay / STUN <-> Windows `Wintun` L3 adapter (`receiver.go`) | **Full-device L3 routing** (TCP, UDP, QUIC/HTTP3, DNS, IPv4/IPv6). |

*(An automatic `userspace_proxy` TCP+DNS fallback also remains intact for environments without native shared libraries.)*

---

## Android App Architecture (8 Screens)

- **Welcome & Onboarding**: Plain-English setup, backend URL + `/api/health` verification, device name & city.
- **Home Dashboard**: Prominent **SHARE INTERNET** & **RECEIVE INTERNET** controls, active session monitor quick-jump, uplink card, live speed & data counters, History & Diagnostics links.
- **Share Internet (Provider)**: Automatic uplink detection, 6-char temporary code + **Quick-Join QR Code (`nexlink://join?code=...&server=...`)**, incoming receiver approve/reject (up to 5 concurrent L3 peers), live throughput & NAT flow counter, automatic WebSocket session resume + uplink handover recovery.
- **Receive Internet**: Session code entry, **CameraX QR Code Scanner**, live provider discovery directory (`WireGuard L3` / `IPv6` badges), VPN consent & tunnel launch, 10-second WireGuard handshake watchdog.
- **Active Connection Dashboard**: Real-time download/upload speeds, total usage, duration, quality badge (`Excellent/Good/Fair/Offline`), NAT flow / handshake telemetry, Exit IP verification, Disconnect.
- **Connection History**: Session totals + persisted logs (role, peer name, code, duration, bytes, verified Exit IP).
- **Network Diagnostics**: Backend `/api/health` check, **UDP Relay Ports (41000–41200) `/api/relay-probe` round-trip test**, STUN NAT probe, **Native Gateway Packet Pipeline Self-Test**, DNS + Exit IP probe, 12 typed diagnostic failure codes with plain-English remediation, and redacted technical logs.
- **Settings & Backend Config**: `AndroidKeyStore` AES-256-GCM encrypted backend URL persistence (no hardcoded localhost/emulator IPs), bandwidth cap slider, Auto-Reconnect & IPv6 toggles, System/Light/Dark themes.

---

## Building the Native Android Gateway (`libnexlink_wg.so`)

Prebuilt 16 KB page-aligned NDK binaries are committed under `app/src/main/jniLibs/{arm64-v8a,armeabi-v7a,x86_64,x86}/libnexlink_wg.so`. To rebuild them from source (requires Go 1.23+ and Android NDK r28+):

```bash
bash android-wg-gateway/build_android_ndk.sh
```

---

## Running Backend & Windows Desktop App

### 1. Start FastAPI Signaling + UDP Relay Backend
Deploy `backend/Dockerfile` on any public VPS / container host with TCP `8000` (or HTTPS reverse proxy) and UDP `41000-41200` open:

```bash
cd backend
docker build -t nexlink-backend .
docker run -d --name nexlink-backend \
  -p 8000:8000 \
  -p 41000-41200:41000-41200/udp \
  -e NEXLINK_PUBLIC_HOST=<PUBLIC_SERVER_IP_OR_DOMAIN> \
  -e NEXLINK_RELAY_PORT_START=41000 \
  -e NEXLINK_RELAY_PORT_END=41200 \
  nexlink-backend
```

Configure `https://<PUBLIC_SERVER_IP_OR_DOMAIN>` (or `http://<PUBLIC_IP>:8000`) inside the Android app and Windows Desktop app.

### 2. Zero-PowerShell Windows Desktop App (`nexlink-gateway.exe`) & Installer
Double-click **`nexlink-gateway.exe`** (or install via Inno Setup `windows-provider/nexlink-installer.iss` -> `NEXLINK-Setup.exe`) to launch the graphical Windows Desktop Controller automatically:
- Auto-detects the active Wi-Fi / Ethernet / Mobile uplink and IPv6 availability (persists configuration in `%APPDATA%\NEXLINK\config.json`).
- **Share Internet**: Displays your 6-char sharing code, approves/rejects up to 5 concurrent remote receivers, and monitors live flows.
- **Receive Internet**: One-click auto-download/verification of `wintun.dll`, one-click UAC elevation if needed, and full-device dual-stack Wintun L3 routing.
- **Built-in Diagnostics**: Tests `/api/health`, `/api/relay-probe` (UDP relay reachability), and public exit IP.

*(Headless CLI flags `-mode provider` / `-mode receiver` remain supported for automated deployments.)*

---

## Android APK Build Instructions

### Debug APK
```bash
./gradlew assembleDebug
```
Output: `app/build/outputs/apk/debug/app-debug.apk` (includes `libnexlink_wg.so` for `arm64-v8a`, `armeabi-v7a`, `x86_64`, and `x86`).

### Signed Release APK
```bash
keytool -genkey -v -keystore my-upload-key.jks -keyalg RSA -keysize 2048 -validity 10000 -alias upload
export KEYSTORE_PATH="$(pwd)/my-upload-key.jks"
export STORE_PASSWORD="<your_store_password>"
export KEY_PASSWORD="<your_key_password>"
./gradlew assembleRelease
```
Output: `app/build/outputs/apk/release/app-release.apk`
