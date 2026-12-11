# NEXLINK Windows Desktop Controller & Gateway

The Windows application enables any Windows 10/11 laptop or desktop (no SIM card required) to act as either an **Internet Provider** (sharing Wi-Fi or Ethernet globally, up to 5 concurrent L3 receivers) or an **Internet Receiver** (full-device Wintun L3 dual-stack IPv4/IPv6 routing).

## Zero-PowerShell Desktop Mode (Default)

Double-click **`nexlink-gateway.exe`** (or install via `NEXLINK-Setup.exe`) without CLI arguments to launch the graphical Desktop Controller:

1. **Automatic Uplink & IPv6 Detection**: Detects the active Windows Wi-Fi, Ethernet, or Mobile interface automatically and persists configuration to `%APPDATA%\NEXLINK\config.json`.
2. **Share Internet (Provider)**: Generates a temporary 6-character code, lets you approve/reject incoming receivers, monitors live TCP/UDP/QUIC flows, and recovers automatically across WebSocket hiccups via `resume_session`.
3. **Receive Internet (Receiver)**: Enter any 6-character session code or `nexlink://join?...` link. Includes one-click automatic download/extraction of official **`wintun.dll`** and one-click UAC elevation (`runas`) when creating the Wintun system adapter.
4. **Built-in Diagnostics**: Verifies signaling `/api/health`, UDP relay round-trip reachability (`/api/relay-probe` across ports `41000–41200`), STUN endpoint, and verified Public Exit IP.

## Building & Packaging on Windows

```powershell
cd windows-provider
.\build_windows_release.ps1
```

Or build the single binary manually:

```powershell
cd windows-provider
go build -trimpath -ldflags="-s -w" -o nexlink-gateway.exe .
```

To generate `NEXLINK-Setup.exe`, compile `windows-provider/nexlink-installer.iss` with Inno Setup 6.

## Headless CLI Mode (Optional)

```powershell
# Share internet:
.\nexlink-gateway.exe -mode provider -server https://<BACKEND_HOST> -location "Shashamane, ET"

# Receive internet (requires Administrator + wintun.dll):
.\nexlink-gateway.exe -mode receiver -code <SESSION_CODE> -server https://<BACKEND_HOST>
```
