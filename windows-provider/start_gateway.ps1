param(
    [Parameter(Mandatory = $true)]
    [string]$ServerWsUrl,
    [string]$DeviceName = $env:COMPUTERNAME,
    [string]$Location = "Shashamane, ET",
    [string]$Uplink = "Wi-Fi",
    [int]$WgPort = 51820
)

$ErrorActionPreference = "Stop"

Write-Host "[NEXLINK] Syncing Go dependencies..." -ForegroundColor Cyan
go get golang.zx2c4.com/wireguard@master gvisor.dev/gvisor@go github.com/gorilla/websocket@latest golang.org/x/crypto@latest
go mod tidy

Write-Host "[NEXLINK] Building nexlink-gateway.exe..." -ForegroundColor Cyan
go build -o nexlink-gateway.exe .

Write-Host "[NEXLINK] Starting NEXLINK Windows Provider Gateway..." -ForegroundColor Green
.\nexlink-gateway.exe `
    -server $ServerWsUrl `
    -name $DeviceName `
    -location $Location `
    -uplink $Uplink `
    -wg-port $WgPort
