# check.ps1 - compile-only verification for the working copy (no packaging, no signing).
# ASCII only: Windows PowerShell 5.1 reads .ps1 as ANSI.
# Usage: powershell -ExecutionPolicy Bypass -File tools\check.ps1 [-Out <dir>]
param([string]$Out = '')
$ErrorActionPreference = 'Continue'
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch { }
$HERE = Split-Path -Parent $MyInvocation.MyCommand.Path
$ROOT = Split-Path -Parent $HERE
$JH = $env:JAVA_HOME
if (-not $JH) { foreach ($c in @('C:\Program Files\Java\jdk-17', 'C:\Program Files\Java\jdk-21', 'C:\Program Files\Android\Android Studio\jbr')) { if (Test-Path $c) { $JH = $c; break } } }
if (-not $JH) {
  $local = Join-Path (Split-Path -Parent (Split-Path -Parent $ROOT)) '_toolchain'
  $found = Get-ChildItem -LiteralPath $local -Directory -Filter 'jdk-17*' -ErrorAction SilentlyContinue | Where-Object { Test-Path (Join-Path $_.FullName 'bin\javac.exe') } | Select-Object -First 1
  if ($found) { $JH = $found.FullName }
}
if (-not $JH) { Write-Host '[check] no JDK found; set JAVA_HOME or place a portable JDK in _toolchain'; exit 2 }
$SDK = $env:ANDROID_HOME
if (-not $SDK) { foreach ($c in @('E:\android-sdk', (Join-Path $env:LOCALAPPDATA 'Android\Sdk'))) { if (Test-Path $c) { $SDK = $c; break } } }
if (-not $SDK) { Write-Host '[check] no Android SDK found; set ANDROID_HOME'; exit 2 }
$JAVAC = Join-Path $JH 'bin\javac.exe'
$plat = Get-ChildItem (Join-Path $SDK 'platforms') -Directory -ErrorAction SilentlyContinue |
  Sort-Object { [int]($_.Name -replace '[^0-9]', '') } | Select-Object -Last 1
if (-not $plat) { Write-Host '[check] no platform in SDK: ' $SDK; exit 2 }
$AJAR = Join-Path $plat.FullName 'android.jar'
if (-not (Test-Path $JAVAC)) { Write-Host '[check] javac not found: ' $JAVAC; exit 2 }
if (-not (Test-Path $AJAR)) { Write-Host '[check] android.jar not found: ' $AJAR; exit 2 }
if (-not $Out) { $Out = Join-Path $ROOT ('build\check-' + $PID) }
New-Item -ItemType Directory -Force -Path $Out | Out-Null
$SRCS = @(Get-ChildItem -Recurse -Filter *.java (Join-Path $ROOT 'src') | ForEach-Object { $_.FullName })
if ($SRCS.Count -eq 0) { Write-Host '[check] no sources'; exit 2 }
$CP = @($AJAR)
foreach ($j in @('libs\onnxruntime.jar', 'libs\zxing-core.jar')) {
  $p = Join-Path $ROOT $j
  if (Test-Path $p) { $CP += $p }
}
& $JAVAC -nowarn -source 8 -target 8 -encoding UTF-8 -classpath ($CP -join ';') -d $Out @SRCS
if ($null -eq $LASTEXITCODE) { $code = 2 } else { $code = $LASTEXITCODE }
Write-Host ('[check] exit=' + $code + ' out=' + $Out)
exit $code
