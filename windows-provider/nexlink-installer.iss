[Setup]
AppName=NEXLINK Remote Internet Sharing
AppVersion=1.0.0
AppPublisher=NEXLINK
DefaultDirName={autopf}\NEXLINK
DefaultGroupName=NEXLINK
OutputBaseFilename=NEXLINK-Setup
Compression=lzma2
SolidCompression=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequired=admin

[Files]
Source: "dist\nexlink-gateway.exe"; DestDir: "{app}"; Flags: ignoreversion
Source: "dist\wintun.dll"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{group}\NEXLINK"; Filename: "{app}\nexlink-gateway.exe"
Name: "{autodesktop}\NEXLINK"; Filename: "{app}\nexlink-gateway.exe"

[Run]
Filename: "{app}\nexlink-gateway.exe"; Description: "Launch NEXLINK"; Flags: nowait postinstall skipifsilent
