# make-splash-preview.ps1 - offline preview of the splash aurora (SplashAurora + BrandMark).
# Usage: powershell -ExecutionPolicy Bypass -File tools\make-splash-preview.ps1
# ASCII only (Windows PowerShell 5.1 reads .ps1 as ANSI).
#
# This is NOT a screenshot of the app: it re-draws the same math with GDI+ so the
# composition (aurora strength, drift, text contrast) can be judged without a device.
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
$HERE = Split-Path -Parent $MyInvocation.MyCommand.Path
$ROOT = Split-Path -Parent $HERE
$OUT = Join-Path $ROOT 'build\splash-aurora-preview.png'

$W = 400
$H = 667
$FRAMES = @(0.15, 0.60, 1.60)

# palette
$TEAL = @(47, 191, 174)
$BLUE = @(14, 127, 184)
$VIOLET = @(122, 63, 184)
$MAGENTA = @(196, 79, 160)
$ON_SURFACE = @(242, 243, 245)
$OUTLINE = @(52, 55, 61)
$TEXT3 = @(110, 116, 126)
$SAFELIGHT = @(232, 80, 60)

$CORE_A = 0x3C / 255.0
$MID_A = 0x18 / 255.0
$MID_POS = 0.45
$FADE_IN = 0.5

# {base x, base y, radius, drift x, drift y, speed x, speed y, phase}
$BLOOMS = @(
  @(0.20, 0.26, 0.62, 0.09, 0.07, 0.95, 0.71, 0.0),
  @(0.80, 0.38, 0.58, 0.08, 0.10, 0.83, 1.07, 2.1),
  @(0.45, 0.80, 0.66, 0.11, 0.06, 0.74, 0.90, 4.2)
)
$HUES = @($TEAL, $VIOLET, $MAGENTA)

function New-Color([int]$a, $rgb) {
  return [System.Drawing.Color]::FromArgb($a, $rgb[0], $rgb[1], $rgb[2])
}

# radial falloff drawn as stacked circles (outer to inner) so the result matches
# the 3-stop RadialGradient used on device
function Draw-Radial($gfx, [single]$cx, [single]$cy, [single]$rad, $rgb, [double]$core, [double]$mid, [double]$midPos, [double]$scale) {
  $N = 56
  $acc = 0.0
  for ($i = 0; $i -le $N; $i++) {
    $u = 1.0 - ($i / [double]$N)
    if ($u -gt $midPos) { $t = ($u - $midPos) / (1.0 - $midPos); $target = $mid * (1.0 - $t) }
    else { $t = $u / $midPos; $target = $core + ($mid - $core) * $t }
    $target = $target * $scale
    $a = 0.0
    if ($target -gt $acc) { $a = 1.0 - ((1.0 - $target) / (1.0 - $acc)); $acc = $target }
    if ($a -le 0.0008) { continue }
    $rr = $rad * $u
    if ($rr -le 0.3) { continue }
    $brush = New-Object System.Drawing.SolidBrush((New-Color ([int][Math]::Round($a * 255)) $rgb))
    $gfx.FillEllipse($brush, [single]($cx - $rr), [single]($cy - $rr), [single]($rr * 2), [single]($rr * 2))
    $brush.Dispose()
  }
}

function Draw-Mark($gfx, [single]$cx, [single]$cy, [single]$size, [double]$open) {
  $ringR = $size * 0.30
  $throat = $ringR * 0.78
  $hexR = $ringR * (0.16 + 0.30 * $open)
  # blade band
  $band = New-Object System.Drawing.SolidBrush((New-Color 248 $ON_SURFACE))
  $gfx.FillEllipse($band, [single]($cx - $throat), [single]($cy - $throat), [single]($throat * 2), [single]($throat * 2))
  $band.Dispose()
  # hexagon opening
  $hex = New-Object System.Drawing.Drawing2D.GraphicsPath
  for ($k = 0; $k -lt 6; $k++) {
    $ang = [Math]::PI * 2 * $k / 6.0
    $px = [single]($cx + $hexR * [Math]::Cos($ang))
    $py = [single]($cy + $hexR * [Math]::Sin($ang))
    if ($k -eq 0) { $hex.StartFigure(); $hex.AddLine($px, $py, $px, $py) } else { $hex.AddLine($px, $py, $px, $py) }
  }
  $hex.CloseFigure()
  $hole = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::Black)
  $gfx.FillPath($hole, $hex)
  $hole.Dispose()
  $hex.Dispose()
  # outer ring
  $pen = New-Object System.Drawing.Pen((New-Color 255 $ON_SURFACE), [single]([Math]::Max(1.0, $ringR * 0.072)))
  $gfx.DrawEllipse($pen, [single]($cx - $ringR), [single]($cy - $ringR), [single]($ringR * 2), [single]($ringR * 2))
  $pen.Dispose()
  # safelight dot + glow
  $dotR = $size * 0.048 * (0.35 + 0.65 * $open)
  Draw-Radial $gfx $cx $cy ([single]($size * 0.070)) $SAFELIGHT 0.216 0.10 0.5 1.0
  $dot = New-Object System.Drawing.SolidBrush((New-Color 255 $SAFELIGHT))
  $gfx.FillEllipse($dot, [single]($cx - $dotR), [single]($cy - $dotR), [single]($dotR * 2), [single]($dotR * 2))
  $dot.Dispose()
}

$bmp = New-Object System.Drawing.Bitmap(($W * $FRAMES.Count), $H)
$gfx = [System.Drawing.Graphics]::FromImage($bmp)
$gfx.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
$gfx.PixelOffsetMode = [System.Drawing.Drawing2D.PixelOffsetMode]::HighQuality
$black = New-Object System.Drawing.SolidBrush([System.Drawing.Color]::Black)

for ($f = 0; $f -lt $FRAMES.Count; $f++) {
  $t = [double]$FRAMES[$f]
  $fx = $f * $W
  $gfx.ResetTransform()
  $gfx.TranslateTransform([single]$fx, [single]0)
  $gfx.FillRectangle($black, 0, 0, $W, $H)

  $k = [Math]::Min(1.0, $t / $FADE_IN)
  $e = 1.0 - (1.0 - $k) * (1.0 - $k) * (1.0 - $k)
  $m = [Math]::Min($W, $H)

  # (1) diagonal aurora tint, slowly swinging
  $tint = New-Object System.Drawing.Drawing2D.LinearGradientBrush(
    (New-Object System.Drawing.PointF([single](-$W * 0.12), [single](-$H * 0.12))),
    (New-Object System.Drawing.PointF([single]($W * 1.12), [single]($H * 1.12))),
    [System.Drawing.Color]::Black, [System.Drawing.Color]::Black)
  # NOTE: on device the tint swings by up to 5 degrees; GDI+ cannot clamp a gradient
  # (WrapMode.Clamp is rejected), so the preview keeps it unrotated and fills only the frame.
  $blend = New-Object System.Drawing.Drawing2D.ColorBlend(5)
  $blend.Colors = @(
    (New-Color ([int][Math]::Round(0x26 * $e)) $TEAL),
    (New-Color ([int][Math]::Round(0x1C * $e)) $BLUE),
    (New-Color 0 @(10, 36, 64)),
    (New-Color ([int][Math]::Round(0x1B * $e)) $VIOLET),
    (New-Color ([int][Math]::Round(0x24 * $e)) $MAGENTA))
  $blend.Positions = @(0.0, 0.26, 0.52, 0.76, 1.0)
  $tint.InterpolationColors = $blend
  $gfx.FillRectangle($tint, 0, 0, $W, $H)
  $tint.Dispose()

  # (2) three drifting blooms
  $spread = 0.55 + 0.45 * $e
  for ($i = 0; $i -lt $BLOOMS.Count; $i++) {
    $b = $BLOOMS[$i]
    $cx = $W * $b[0] + $m * $b[3] * [Math]::Sin($t * $b[5] + $b[7])
    $cy = $H * $b[1] + $m * $b[4] * [Math]::Cos($t * $b[6] + $b[7] * 1.7)
    $rad = $m * $b[2] * $spread * (1.0 + 0.08 * [Math]::Sin($t * 1.3 + $b[7]))
    Draw-Radial $gfx ([single]$cx) ([single]$cy) ([single]$rad) $HUES[$i] $CORE_A $MID_A $MID_POS $e
  }

  # (3) top ambient light
  Draw-Radial $gfx ([single]($W * 0.5)) ([single](-$H * 0.12)) ([single]($H * 0.55)) @(255, 255, 255) (0x12 / 255.0) (0x12 / 255.0) 0.5 $e

  # (4) brand mark + wordmark, same geometry as Splash
  $p = [Math]::Min(1.0, ($t * 1000.0) / 620.0)
  $open = 1.0 - (1.0 - $p) * (1.0 - $p) * (1.0 - $p)
  Draw-Mark $gfx ([single]($W / 2.0)) ([single]300) ([single]58) $open
  $fontWord = New-Object System.Drawing.Font('Segoe UI', 15, [System.Drawing.FontStyle]::Regular)
  $fontTag = New-Object System.Drawing.Font('Segoe UI', 6.5, [System.Drawing.FontStyle]::Regular)
  $fmt = New-Object System.Drawing.StringFormat
  $fmt.Alignment = [System.Drawing.StringAlignment]::Center
  $wordBrush = New-Object System.Drawing.SolidBrush((New-Color 255 $ON_SURFACE))
  $gfx.DrawString('DarkRoom', $fontWord, $wordBrush, (New-Object System.Drawing.RectangleF(0, 338, $W, 24)), $fmt)
  $wordBrush.Dispose()
  $ruleBrush = New-Object System.Drawing.SolidBrush((New-Color 255 $OUTLINE))
  $gfx.FillRectangle($ruleBrush, [single](($W / 2.0) - 22), [single]370, [single]44, [single]1)
  $ruleBrush.Dispose()
  $tagBrush = New-Object System.Drawing.SolidBrush((New-Color 255 $TEXT3))
  $gfx.DrawString('CAPTURE  DEVELOP  RETOUCH', $fontTag, $tagBrush, (New-Object System.Drawing.RectangleF(0, 378, $W, 14)), $fmt)
  $gfx.DrawString('t = ' + $t.ToString('0.00') + ' s', $fontTag, $tagBrush, (New-Object System.Drawing.RectangleF(0, 640, $W, 14)), $fmt)
  $tagBrush.Dispose()
  $fontWord.Dispose()
  $fontTag.Dispose()
  $fmt.Dispose()
}

$gfx.Dispose()
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $OUT) | Out-Null
$bmp.Save($OUT, [System.Drawing.Imaging.ImageFormat]::Png)
$bmp.Dispose()
Write-Host ('[splash-preview] wrote ' + $OUT)
