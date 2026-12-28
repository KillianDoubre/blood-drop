# Retire Blood Drop. Les fichiers reçus et ceux de Google Drive ne sont pas touchés.
#   powershell -ExecutionPolicy Bypass -File windows\uninstall.ps1 [-RemoveData]
# -RemoveData supprime aussi la connexion, les réglages et l'historique.
param([switch]$RemoveData)
$ErrorActionPreference = 'Stop'
$app = "$env:LOCALAPPDATA\Programs\BloodDrop"
Get-Process blooddropw -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq "$app\blooddropw.exe" } | Stop-Process -Force -PassThru | Wait-Process

$user = [Microsoft.Win32.Registry]::CurrentUser
foreach ($k in 'Software\Classes\*\shell\BloodDrop', 'Software\Classes\blooddrop', 'Software\Classes\AppUserModelId\BloodDrop.App') { $user.DeleteSubKeyTree($k, $false) }
$run = $user.OpenSubKey('Software\Microsoft\Windows\CurrentVersion\Run', $true)
if ($run) { $run.DeleteValue('BloodDrop', $false); $run.Close() }
$envKey = $user.OpenSubKey('Environment', $true)
$path = [string]$envKey.GetValue('Path', '', 'DoNotExpandEnvironmentNames')
$kept = ($path -split ';' | Where-Object { $_ -ne $app }) -join ';'
if ($kept -ne $path) { $envKey.SetValue('Path', $kept, $envKey.GetValueKind('Path')) }
$envKey.Close()
if (Test-Path $app) { Remove-Item $app -Recurse -Force }
if ($RemoveData -and (Test-Path "$env:LOCALAPPDATA\BloodDrop")) { Remove-Item "$env:LOCALAPPDATA\BloodDrop" -Recurse -Force }
Write-Host 'Blood Drop est désinstallé.'
