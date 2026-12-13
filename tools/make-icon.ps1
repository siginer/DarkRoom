# make-icon.ps1 - draw the refined darkroom launcher icon (aperture blades + safelight dot).
# Usage: powershell -ExecutionPolicy Bypass -File tools\make-icon.ps1
# ASCII only (Windows PowerShell 5.1 reads .ps1 as ANSI).
# NOTE: PowerShell variable names are case-insensitive - never reuse a name with different case.
# NOTE: the adaptive icon (API 26+, and this app is minSdk 29) now uses the VectorDrawable layers
# written by tools\make-icon-vector.ps1. These PNGs are only the legacy fallback - keep both in sync.
#
# Geometry (ratios are relative to the outer ring radius R):
#   hexagon opening : circumradius = R * HEX_RATIO, six straight chords
#   blades          : six leaves; inner edge = one hexagon chord, side edges =
#                     the extended hexagon chords (classic iris skew), outer
#                     edge clipped to the throat circle R * THROAT
#   seams           : shadow line plus lit hairline along every blade edge
#   safelight       : red dot at the center with a restrained glow
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
$HERE = Split-Path -Parent $MyInvocation.MyCommand.Path
$RES = Join-Path (Split-Path -Parent $HERE) 'res'

# palette - no new colors, alpha only
$WHITE = [System.Drawing.Color]::FromArgb(255, 242, 243, 245)
$RED   = [System.Drawing.Color]::FromArgb(255, 232, 80, 60)
$GLOW  = [System.Drawing.Color]::FromArgb(255, 46, 14, 11)
$BLACK = [System.Drawing.Color]::FromArgb(255, 0, 0, 0)

# geometry constants
$HEX_RATIO = 0.46
$THROAT    = 0.78
$RING_W    = 0.072
$BLADE_HI  = 248
$BLADE_LO  = 188
$SEAM_DARK = 235
$SEAM_LIT  = 225
$SEAM_WD   = 0.010
$SEAM_WL   = 0.008
$SEAM_OFF  = 0.013
$DOT_R     = 0.048
$DOT_GLOW  = 0.070
$BG_GLOW   = 0.85

function New-Bitmap([int]$px) {
  $bmp = New-Object System.Drawing.Bitmap($px, $px)
  $gfx = [System.Drawing.Graphics]::FromImage($bmp)
  $gfx.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
  $gfx.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
  $gfx.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
  return $bmp
}

function Get-Gfx($bmp) { return [System.Drawing.Graphics]::FromImage($bmp) }

function Draw-Glow($gfx, [int]$px, [double]$strength) {
  $cx = $px / 2.0
  $rad = $px * 0.62
  $path = New-Object System.Drawing.Drawing2D.GraphicsPath
  $path.AddEllipse([single]($cx - $rad), [single]($cx - $rad), [single]($rad * 2), [single]($rad * 2))
  $brush = New-Object System.Drawing.Drawing2D.PathGradientBrush($path)
  $brush.CenterPoint = New-Object System.Drawing.PointF([single]$cx, [single]$cx)
  $brush.CenterColor = [System.Drawing.Color]::FromArgb([int](255 * $strength), $GLOW.R, $GLOW.G, $GLOW.B)
  $brush.SurroundColors = @([System.Drawing.Color]::FromArgb(0, 0, 0, 0))
  $gfx.FillPath($brush, $path)
  $brush.Dispose()
  $path.Dispose()
}

function Get-Vertex([double]$cx, [double]$cy, [double]$r, [double]$ang) {
  return (New-Object System.Drawing.PointF([single]($cx + $r * [Math]::Cos($ang)), [single]($cy + $r * [Math]::Sin($ang))))
}

# intersect a ray (unit direction) with the circle centered at (cx,cy)
function Get-RayHit([double]$cx, [double]$cy, [double]$sx, [double]$sy, [double]$dx, [double]$dy, [double]$rad) {
  $fx = $sx - $cx
  $fy = $sy - $cy
  $b = $dx * $fx + $dy * $fy
  $c = $fx * $fx + $fy * $fy - $rad * $rad
  $disc = $b * $b - $c
  if ($disc -lt 0) { $disc = 0 }
  $t = -$b + [Math]::Sqrt($disc)
  if ($t -lt 0) { $t = 0 }
  return (New-Object System.Drawing.PointF([single]($sx + $t * $dx), [single]($sy + $t * $dy)))
}

# one aperture blade: inner edge = hexagon chord, sides = extended chords,
# outer edge = throat arc. Returns the path and the leading seam segment.
function Get-Blade([double]$cx, [double]$cy, [double]$h, [double]$throat, [int]$k) {
  $step = [Math]::PI / 3.0
  $vPrev = Get-Vertex $cx $cy $h ($step * ($k - 1))
  $vCur  = Get-Vertex $cx $cy $h ($step * $k)
  $vNext = Get-Vertex $cx $cy $h ($step * ($k + 1))
  $adx = $vCur.X - $vPrev.X
  $ady = $vCur.Y - $vPrev.Y
  $alen = [Math]::Sqrt($adx * $adx + $ady * $ady)
  $adx = $adx / $alen
  $ady = $ady / $alen
  $bdx = $vNext.X - $vCur.X
  $bdy = $vNext.Y - $vCur.Y
  $blen = [Math]::Sqrt($bdx * $bdx + $bdy * $bdy)
  $bdx = $bdx / $blen
  $bdy = $bdy / $blen
  $pHit = Get-RayHit $cx $cy $vCur.X $vCur.Y $adx $ady $throat
  $qHit = Get-RayHit $cx $cy $vNext.X $vNext.Y $bdx $bdy $throat
  $path = New-Object System.Drawing.Drawing2D.GraphicsPath
  $path.StartFigure()
  $path.AddLine($vCur, $vNext)
  $path.AddLine($vNext, $qHit)
  $angP = [Math]::Atan2($pHit.Y - $cy, $pHit.X - $cx) * 180.0 / [Math]::PI
  $angQ = [Math]::Atan2($qHit.Y - $cy, $qHit.X - $cx) * 180.0 / [Math]::PI
  $rect = New-Object System.Drawing.RectangleF([single]($cx - $throat), [single]($cy - $throat), [single]($throat * 2), [single]($throat * 2))
  $sweep = $angP - $angQ
  if ($sweep -gt 0) { $sweep = $sweep - 360.0 }
  $path.AddArc($rect, [single]$angQ, [single]$sweep)
  $path.AddLine($pHit, $vCur)
  $path.CloseFigure()
  return @{ Path = $path; SeamA = $vNext; SeamB = $qHit }
}

function Draw-Iris($gfx, [int]$px, [double]$ringScale, [double]$hexRatio) {
  $cx = $px / 2.0
  $cy = $px / 2.0
  $ringR = $px * $ringScale
  $h = $ringR * $hexRatio
  $throat = $ringR * $THROAT

  # blade body: every leaf is ramped across its own width, so the six leaves
  # read as separate machined plates instead of one flat disc
  $apothem = $h * [Math]::Cos([Math]::PI / 6.0)
  $lit = [System.Drawing.Color]::FromArgb($BLADE_HI, $WHITE.R, $WHITE.G, $WHITE.B)
  $dim = [System.Drawing.Color]::FromArgb($BLADE_LO, $WHITE.R, $WHITE.G, $WHITE.B)
  $seams = @()
  for ($k = 0; $k -lt 6; $k++) {
    $blade = Get-Blade $cx $cy $h $throat $k
    $mid = [Math]::PI / 3.0 * $k + [Math]::PI / 6.0
    $nx = [Math]::Cos($mid)
    $ny = [Math]::Sin($mid)
    $g0 = New-Object System.Drawing.PointF([single]($cx + $apothem * $nx), [single]($cy + $apothem * $ny))
    $g1 = New-Object System.Drawing.PointF([single]($cx + 2.0 * $apothem * $nx), [single]($cy + 2.0 * $apothem * $ny))
    $body = New-Object System.Drawing.Drawing2D.LinearGradientBrush($g0, $g1, $lit, $dim)
    $gfx.FillPath($body, $blade.Path)
    $body.Dispose()
    $blade.Path.Dispose()
    $seams += ,@($blade.SeamA, $blade.SeamB, $nx, $ny)
  }

  # blade edges: shadow first, then a lit hairline on top of it
  $penShadow = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb($SEAM_DARK, 0, 0, 0), [single]([Math]::Max(1.0, $ringR * $SEAM_WD)))
  $penShadow.StartCap = [System.Drawing.Drawing2D.LineCap]::Flat
  $penShadow.EndCap = [System.Drawing.Drawing2D.LineCap]::Flat
  $penLit = New-Object System.Drawing.Pen([System.Drawing.Color]::FromArgb($SEAM_LIT, $WHITE.R, $WHITE.G, $WHITE.B), [single]([Math]::Max(1.0, $ringR * $SEAM_WL)))
  $penLit.StartCap = [System.Drawing.Drawing2D.LineCap]::Flat
  $penLit.EndCap = [System.Drawing.Drawing2D.LineCap]::Flat
  foreach ($s in $seams) {
    $gfx.DrawLine($penShadow, $s[0].X, $s[0].Y, $s[1].X, $s[1].Y)
  }
  foreach ($s in $seams) {
    $ox = $s[2] * $ringR * $SEAM_OFF
    $oy = $s[3] * $ringR * $SEAM_OFF
    $gfx.DrawLine($penLit, $s[0].X + $ox, $s[0].Y + $oy, $s[1].X + $ox, $s[1].Y + $oy)
  }
  $penShadow.Dispose()
  $penLit.Dispose()

  # outer ring: ONE stroked ellipse with a gradient pen.
  # (the old version stitched 72 short arcs - the overlaps and butt caps left visible steps)
  $rd = $ringR * 0.7071068
  $rg0 = New-Object System.Drawing.PointF([single]($cx - $rd), [single]($cy - $rd))
  $rg1 = New-Object System.Drawing.PointF([single]($cx + $rd), [single]($cy + $rd))
  $ringBrush = New-Object System.Drawing.Drawing2D.LinearGradientBrush($rg0, $rg1, [System.Drawing.Color]::FromArgb(255, $WHITE.R, $WHITE.G, $WHITE.B), [System.Drawing.Color]::FromArgb(188, $WHITE.R, $WHITE.G, $WHITE.B))
  $ringPen = New-Object System.Drawing.Pen($ringBrush, [single]($ringR * $RING_W))
  $gfx.DrawEllipse($ringPen, [single]($cx - $ringR), [single]($cy - $ringR), [single]($ringR * 2), [single]($ringR * 2))
  $ringPen.Dispose()
  $ringBrush.Dispose()

  # safelight dot with a restrained glow
  $dotR = $px * $DOT_R
  $glowR = $px * $DOT_GLOW
  $halo = New-Object System.Drawing.Drawing2D.GraphicsPath
  $halo.AddEllipse([single]($cx - $glowR), [single]($cy - $glowR), [single]($glowR * 2), [single]($glowR * 2))
  $haloBrush = New-Object System.Drawing.Drawing2D.PathGradientBrush($halo)
  $haloBrush.CenterPoint = New-Object System.Drawing.PointF([single]$cx, [single]$cy)
  $haloBrush.CenterColor = [System.Drawing.Color]::FromArgb(55, $RED.R, $RED.G, $RED.B)
  $haloBrush.SurroundColors = @([System.Drawing.Color]::FromArgb(0, $RED.R, $RED.G, $RED.B))
  $gfx.FillPath($haloBrush, $halo)
  $haloBrush.Dispose()
  $halo.Dispose()
  $dot = New-Object System.Drawing.SolidBrush($RED)
  $gfx.FillEllipse($dot, [single]($cx - $dotR), [single]($cy - $dotR), [single]($dotR * 2), [single]($dotR * 2))
  $dot.Dispose()
}

function Save-Png($bmp, [string]$rel) {
  $full = Join-Path $RES $rel
  $dir = Split-Path -Parent $full
  if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
  $bmp.Save($full, [System.Drawing.Imaging.ImageFormat]::Png)
  Write-Host ('  wrote ' + $rel)
}

# adaptive: 108dp canvas, logo must stay inside the 72dp safe zone (radius 0.333)
$map = @{ 'mdpi' = 108; 'hdpi' = 162; 'xhdpi' = 216; 'xxhdpi' = 324; 'xxxhdpi' = 432 }
foreach ($k in $map.Keys) {
  $px = $map[$k]
  $bmp = New-Bitmap $px
  $gfx = Get-Gfx $bmp
  Draw-Iris $gfx $px 0.27 $HEX_RATIO
  $gfx.Dispose()
  Save-Png $bmp ('mipmap-' + $k + '\ic_launcher_foreground.png')
  $bmp.Dispose()

  $bmp = New-Bitmap $px
  $gfx = Get-Gfx $bmp
  $gfx.Clear($BLACK)
  Draw-Glow $gfx $px $BG_GLOW
  $gfx.Dispose()
  Save-Png $bmp ('mipmap-' + $k + '\ic_launcher_background.png')
  $bmp.Dispose()
}

# legacy square icon
$legacy = @{ 'mdpi' = 48; 'hdpi' = 72; 'xhdpi' = 96; 'xxhdpi' = 144; 'xxxhdpi' = 192 }
foreach ($k in $legacy.Keys) {
  $px = $legacy[$k]
  $bmp = New-Bitmap $px
  $gfx = Get-Gfx $bmp
  $gfx.Clear($BLACK)
  Draw-Glow $gfx $px $BG_GLOW
  Draw-Iris $gfx $px 0.33 $HEX_RATIO
  $gfx.Dispose()
  Save-Png $bmp ('mipmap-' + $k + '\ic_launcher.png')
  $bmp.Dispose()
}
Write-Host 'icon done'



