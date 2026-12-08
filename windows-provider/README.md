# NEXLINK Windows Provider & Receiver Gateway

The Windows gateway enables a Windows 10/11 laptop or desktop (e.g., in **Shashamane**) with Wi-Fi or Ethernet (no SIM card required) to act as an encrypted WireGuard internet gateway for remote Android or Windows receivers (e.g., in **Haramaya**).

## Option A: Native WireGuard for Windows + PowerShell NAT Gateway (Recommended for Phase 1 Production Test)

Using WireGuard for Windows (`wireguard.exe`) + Windows `New-NetNat` ensures full kernel-speed IPv4 forwarding and DNS resolution out of your Windows Wi-Fi/Ethernet adapter while blocking access to your private LAN:

1. Install **WireGuard for Windows** (`https://www.wireguard.com/install/`).
2. Enable IPv4 forwarding and NAT on Windows (PowerShell as Administrator):
   ```powershell
   Set-NetIPInterface -Forwarding Enabled
   New-NetNat -Name "NexlinkGatewayNAT" -InternalIPInterfaceAddressPrefix "10.66.0.0/24"
   # Block receiver from accessing local LAN subnets (only allow internet exit)
   New-NetFirewallRule -DisplayName "NEXLINK Block LAN" -Direction Outbound -InterfaceAlias "NexlinkProvider" -RemoteAddress 192.168.0.0/16,10.0.0.0/8,172.16.0.0/12 -Action Block
   ```
3. Run the Go signaling gateway (`nexlink-gateway.exe`) to register with the FastAPI backend, approve incoming requests from the Haramaya Android app, and apply peer keys + UDP relay endpoints dynamically.

## Option B: Build the Go Userspace Gateway

```powershell
cd windows-provider
go mod tidy
go build -o nexlink-gateway.exe .
.\nexlink-gateway.exe -server ws://<BACKEND_HOST>:8000 -location "Shashamane, ET" -uplink "Wi-Fi"
```
