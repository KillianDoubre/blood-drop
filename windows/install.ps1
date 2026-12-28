# Installe Blood Drop pour l'utilisateur courant. Aucun droit administrateur nécessaire.
#   powershell -ExecutionPolicy Bypass -File windows\install.ps1 [-NoAutostart] [-NoStart] [-NoPath]
param([switch]$NoAutostart, [switch]$NoStart, [switch]$NoPath)
$ErrorActionPreference = 'Stop'
$dist = "$PSScriptRoot\dist"
if (-not (Test-Path "$dist\blooddropw.exe")) { throw 'Lancez d''abord windows\build.ps1.' }
$app = "$env:LOCALAPPDATA\Programs\BloodDrop"

Get-Process blooddropw -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq "$app\blooddropw.exe" } | Stop-Process -Force -PassThru | Wait-Process
New-Item $app -ItemType Directory -Force | Out-Null
Copy-Item "$dist\*" $app -Force
$client = "$PSScriptRoot\secrets\oauth_client.json"
$data = "$env:LOCALAPPDATA\BloodDrop"
New-Item $data -ItemType Directory -Force | Out-Null
# Déjà relié : la session chiffrée suffit, pas de copie en clair.
if ((Test-Path $client) -and -not (Test-Path "$data\session.dpapi")) { Copy-Item $client "$data\oauth_client.json" -Force }

# Clé, puis valeurs. L'API .NET évite que PowerShell prenne « * » pour un joker.
function Set-Key([string]$path, [hashtable]$values) {
    $k = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey($path)
    foreach ($v in $values.GetEnumerator()) { $k.SetValue($v.Key, $v.Value) }
    $k.Close()
}
$exe = "$app\blooddropw.exe"
# Clic droit sur un fichier.
Set-Key 'Software\Classes\*\shell\BloodDrop' @{ MUIVerb = 'Envoyer via Blood Drop'; Icon = "$app\blooddrop.ico" }
Set-Key 'Software\Classes\*\shell\BloodDrop\command' @{ '' = """$exe"" send --notify ""%1""" }
# Boutons des notifications.
Set-Key 'Software\Classes\blooddrop' @{ '' = 'URL:Blood Drop'; 'URL Protocol' = '' }
Set-Key 'Software\Classes\blooddrop\shell\open\command' @{ '' = """$exe"" handle ""%1""" }
Set-Key 'Software\Classes\AppUserModelId\BloodDrop.App' @{ DisplayName = 'Blood Drop'; IconUri = "$app\blooddrop.png" }
if (-not $NoAutostart) { Set-Key 'Software\Microsoft\Windows\CurrentVersion\Run' @{ BloodDrop = """$exe"" daemon" } }

# Commande « blooddrop » dans les nouveaux terminaux.
if (-not $NoPath) {
    $envKey = [Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Environment')
    $path = [string]$envKey.GetValue('Path', '', 'DoNotExpandEnvironmentNames')
    if (($path -split ';') -notcontains $app) {
        $kind = if ($envKey.GetValueNames() -contains 'Path') { $envKey.GetValueKind('Path') } else { 'ExpandString' }
        $envKey.SetValue('Path', ($path.TrimEnd(';') + ";$app").TrimStart(';'), $kind)
        # Écrire une variable vide fait prévenir l'Explorateur du changement.
        [Environment]::SetEnvironmentVariable('BLOODDROP_SETUP', $null, 'User')
    }
    $envKey.Close()
}

if (-not $NoStart) { Start-Process $exe daemon }
Write-Host "Installé dans $app"
if (-not (Test-Path "$data\session.dpapi")) { Write-Host "Pour relier Google Drive : & ""$app\blooddrop.exe"" auth"; Write-Host 'La commande courte « blooddrop » marchera après avoir fermé toutes les fenêtres de terminal.' }
