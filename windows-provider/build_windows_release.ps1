$ErrorActionPreference = "Stop"

Write-Host "[NEXLINK] Building Windows Desktop & CLI Executable (nexlink-gateway.exe)..." -ForegroundColor Cyan
New-Item -ItemType Directory -Force -Path ".\dist" | Out-Null

$env:GOOS = "windows"
$env:GOARCH = "amd64"
$env:CGO_ENABLED = "0"
go mod tidy
go build -trimpath -ldflags="-s -w" -o ".\dist\nexlink-gateway.exe" .

# Bundle official Wintun 0.14.1 amd64 driver beside the executable so Windows Receivers work out-of-the-box
$wintunZip = Join-Path $env:TEMP "wintun-0.14.1.zip"
$wintunExtract = Join-Path $env:TEMP "wintun-extract"
Invoke-WebRequest -Uri "https://www.wintun.net/builds/wintun-0.14.1.zip" -OutFile $wintunZip
if (Test-Path $wintunExtract) { Remove-Item -Recurse -Force $wintunExtract }
Expand-Archive -Path $wintunZip -DestinationPath $wintunExtract -Force
Copy-Item (Join-Path $wintunExtract "wintun\bin\amd64\wintun.dll") ".\dist\wintun.dll" -Force

Write-Host "[NEXLINK] Release files ready under .\dist\ :" -ForegroundColor Green
Get-ChildItem ".\dist"
Write-Host "Optional: Compile .\nexlink-installer.iss with Inno Setup (iscc) to generate NEXLINK-Setup.exe" -ForegroundColor Yellow
