# Run as Administrator in Windows PowerShell to configure NAT gateway & LAN isolation
param(
    [string]$TunnelSubnet = "10.66.0.0/24",
    [string]$NatName = "NexlinkGatewayNAT",
    [string]$TunnelInterfaceAlias = "NexlinkProvider"
)

Write-Host "[NEXLINK] Enabling IPv4 forwarding..." -ForegroundColor Cyan
Set-NetIPInterface -Forwarding Enabled

$existingNat = Get-NetNat -Name $NatName -ErrorAction SilentlyContinue
if (-not $existingNat) {
    Write-Host "[NEXLINK] Creating NetNat $NatName for $TunnelSubnet..." -ForegroundColor Cyan
    New-NetNat -Name $NatName -InternalIPInterfaceAddressPrefix $TunnelSubnet | Out-Null
} else {
    Write-Host "[NEXLINK] NetNat $NatName already exists." -ForegroundColor Green
}

$ruleName = "NEXLINK_Block_Local_LAN"
if (-not (Get-NetFirewallRule -DisplayName $ruleName -ErrorAction SilentlyContinue)) {
    Write-Host "[NEXLINK] Adding LAN isolation firewall rule..." -ForegroundColor Cyan
    New-NetFirewallRule `
        -DisplayName $ruleName `
        -Direction Outbound `
        -InterfaceAlias $TunnelInterfaceAlias `
        -RemoteAddress 192.168.0.0/16,10.0.0.0/8,172.16.0.0/12,169.254.0.0/16 `
        -Action Block | Out-Null
}

Write-Host "[NEXLINK] Windows gateway NAT & LAN isolation ready." -ForegroundColor Green
