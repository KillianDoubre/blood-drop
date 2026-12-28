# Compile Blood Drop dans windows\dist.
# Usage : powershell -ExecutionPolicy Bypass -File windows\build.ps1
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot
$blood = (Get-Command blood -ErrorAction SilentlyContinue).Source
if (-not $blood) { $blood = "$env:LOCALAPPDATA\Programs\Blood\bin\blood.exe" }
New-Item dist -ItemType Directory -Force | Out-Null
& $blood build -o dist/blooddrop.exe
if ($LASTEXITCODE) { throw 'La compilation a échoué.' }

# blooddropw.exe : le même programme sans fenêtre de console (tray, clic droit, notifications).
$bytes = [IO.File]::ReadAllBytes("$PSScriptRoot\dist\blooddrop.exe")
$pe = [BitConverter]::ToInt32($bytes, 0x3C)
if ([BitConverter]::ToUInt32($bytes, $pe) -ne 0x4550 -or [BitConverter]::ToUInt16($bytes, $pe + 0x5C) -ne 3) { throw 'Format d''exécutable inattendu.' }
$bytes[$pe + 0x5C] = 2
[IO.File]::WriteAllBytes("$PSScriptRoot\dist\blooddropw.exe", $bytes)
Copy-Item icons\* dist -Force
Write-Host 'Prêt : windows\dist'
