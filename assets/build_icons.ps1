# Découpe la planche source et produit les icônes Windows et Android.
# Usage : powershell -ExecutionPolicy Bypass -File assets\build_icons.ps1
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
$root = Split-Path $PSScriptRoot
$src = [Drawing.Bitmap]::FromFile("$PSScriptRoot\source\blood-drop-asset-kit.jpg")

function New-Canvas([int]$w, [int]$h) { New-Object Drawing.Bitmap $w, $h, ([Drawing.Imaging.PixelFormat]::Format32bppArgb) }
function Get-Scaled($bmp, [int]$w, [int]$h) {
    $out = New-Canvas $w $h
    $g = [Drawing.Graphics]::FromImage($out)
    $g.InterpolationMode = 'HighQualityBicubic'; $g.PixelOffsetMode = 'HighQuality'; $g.CompositingQuality = 'HighQuality'
    $wrap = New-Object Drawing.Imaging.ImageAttributes
    $wrap.SetWrapMode('TileFlipXY')
    $g.DrawImage($bmp, (New-Object Drawing.Rectangle 0, 0, $w, $h), 0, 0, $bmp.Width, $bmp.Height, 'Pixel', $wrap)
    $g.Dispose()
    $out
}
function Get-Crop([int]$x, [int]$y, [int]$w, [int]$h) {
    $out = New-Canvas $w $h
    $g = [Drawing.Graphics]::FromImage($out)
    $g.DrawImage($src, (New-Object Drawing.Rectangle 0, 0, $w, $h), (New-Object Drawing.Rectangle $x, $y, $w, $h), 'Pixel')
    $g.Dispose()
    $out
}
# Coins arrondis transparents.
function Get-Rounded($bmp, [single]$r) {
    $n = $bmp.Width
    $out = New-Canvas $n $n
    $g = [Drawing.Graphics]::FromImage($out)
    $g.SmoothingMode = 'AntiAlias'
    $p = New-Object Drawing.Drawing2D.GraphicsPath
    $d = 2 * $r; $e = $n - 1 - $d
    $p.AddArc(0, 0, $d, $d, 180, 90); $p.AddArc($e, 0, $d, $d, 270, 90); $p.AddArc($e, $e, $d, $d, 0, 90); $p.AddArc(0, $e, $d, $d, 90, 90)
    $p.CloseFigure()
    $g.FillPath((New-Object Drawing.TextureBrush $bmp), $p)
    $g.Dispose()
    $out
}
# Silhouette d'une seule couleur : le trait est blanc, le halo rouge a peu de vert.
function Get-Glyph([int]$x, [int]$y, [int]$w, [int]$h, [Drawing.Color]$ink, [double]$margin) {
    $c = Get-Crop $x $y $w $h
    $m = New-Canvas $w $h
    for ($i = 0; $i -lt $w; $i++) { for ($j = 0; $j -lt $h; $j++) {
        $a = [Math]::Max(0, [Math]::Min(255, ($c.GetPixel($i, $j).G - 95) * 255 / 115))
        $m.SetPixel($i, $j, [Drawing.Color]::FromArgb([int]$a, $ink))
    } }
    $n = [int]([Math]::Max($w, $h) * (1 + 2 * $margin))
    $out = New-Canvas $n $n
    $g = [Drawing.Graphics]::FromImage($out)
    $g.DrawImage($m, [int](($n - $w) / 2), [int](($n - $h) / 2), $w, $h)
    $g.Dispose()
    $out
}
function Save-Png($bmp, [string]$path) {
    [IO.Directory]::CreateDirectory((Split-Path $path)) | Out-Null
    $bmp.Save($path, [Drawing.Imaging.ImageFormat]::Png)
}
# 256 px en PNG, le reste en BMP 32 bits : certains lecteurs d'icônes refusent les petits PNG.
function Get-IcoImage($b) {
    $s = New-Object IO.MemoryStream
    if ($b.Width -ge 256) { $b.Save($s, [Drawing.Imaging.ImageFormat]::Png); return $s.ToArray() }
    $n = $b.Width
    $w = New-Object IO.BinaryWriter $s
    $w.Write([uint32]40); $w.Write([int]$n); $w.Write([int](2 * $n)); $w.Write([uint16]1); $w.Write([uint16]32)
    for ($i = 0; $i -lt 6; $i++) { $w.Write([uint32]0) }
    for ($y = $n - 1; $y -ge 0; $y--) { for ($x = 0; $x -lt $n; $x++) { $w.Write([int]$b.GetPixel($x, $y).ToArgb()) } }
    $w.Write((New-Object byte[] ([Math]::Ceiling($n / 32) * 4 * $n)))
    return $s.ToArray()
}
function Save-Ico([string]$path, $images) {
    [IO.Directory]::CreateDirectory((Split-Path $path)) | Out-Null
    $data = foreach ($b in $images) { , (Get-IcoImage $b) }
    $w = New-Object IO.BinaryWriter ([IO.File]::Create($path))
    $w.Write([uint16]0); $w.Write([uint16]1); $w.Write([uint16]$images.Count)
    $at = 6 + 16 * $images.Count
    for ($i = 0; $i -lt $images.Count; $i++) {
        $n = $images[$i].Width -band 255 # 256 s'écrit 0
        $w.Write([byte]$n); $w.Write([byte]$n); $w.Write([uint16]0); $w.Write([uint16]1); $w.Write([uint16]32)
        $w.Write([uint32]$data[$i].Length); $w.Write([uint32]$at)
        $at += $data[$i].Length
    }
    foreach ($d in $data) { $w.Write([byte[]]$d) }
    $w.Close()
}

# Windows : dessin complet en grand, dessin simplifié en petit.
$big = Get-Rounded (Get-Crop 258 350 546 546) 106
$small = Get-Rounded (Get-Crop 329 1170 167 167) 29
$sizes = foreach ($n in 16, 20, 24, 32, 40) { Get-Scaled $small $n $n }
$sizes += foreach ($n in 48, 64, 128, 256) { Get-Scaled $big $n $n }
Save-Ico "$root\windows\icons\blooddrop.ico" $sizes
Save-Png (Get-Scaled $big 256 256) "$root\windows\icons\blooddrop.png"

# Zone de notification : goutte rouge sans fond, lisible en thème clair comme en thème sombre.
$red = Get-Glyph 600 1186 122 134 ([Drawing.Color]::FromArgb(242, 60, 65)) 0.02
Save-Ico "$root\windows\icons\tray.ico" @(foreach ($n in 16, 20, 24, 32, 48) { Get-Scaled $red $n $n })

Save-Png (Get-Crop 1120 1150 700 210) "$PSScriptRoot\brandmark.png"

# Android : la partie visible (72 dp sur 108) correspond à l'intérieur de l'icône, sans son cadre.
$inner = Get-Crop 303 395 456 456
$layer = New-Canvas 684 684
for ($i = 0; $i -lt 684; $i++) { for ($j = 0; $j -lt 684; $j++) {
    $x = [Math]::Max(0, [Math]::Min(455, $i - 114)); $y = [Math]::Max(0, [Math]::Min(455, $j - 114))
    $layer.SetPixel($i, $j, $inner.GetPixel($x, $y))
} }
$white = Get-Glyph 600 1186 122 134 ([Drawing.Color]::White) 0.04
$mono = Get-Glyph 600 1186 122 134 ([Drawing.Color]::White) 0.55
$res = "$root\android\app\src\main\res"
foreach ($d in @{ mdpi = 1; hdpi = 1.5; xhdpi = 2; xxhdpi = 3; xxxhdpi = 4 }.GetEnumerator()) {
    Save-Png (Get-Scaled $layer (108 * $d.Value) (108 * $d.Value)) "$res\mipmap-$($d.Key)\ic_launcher_foreground.png"
    Save-Png (Get-Scaled $mono (108 * $d.Value) (108 * $d.Value)) "$res\mipmap-$($d.Key)\ic_launcher_monochrome.png"
    Save-Png (Get-Scaled $white (24 * $d.Value) (24 * $d.Value)) "$res\drawable-$($d.Key)\ic_stat_drop.png"
}
Write-Host 'Icônes produites.'
