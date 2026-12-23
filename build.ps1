# build.ps1 - DarkRoom 0.5.61, gradle-free build (JDK + build-tools + platform, no NDK).
#
# SANITIZED COPY shipped in the porting kit: the sign step reads the keystore path, both
# passwords and the key alias from environment variables. This file contains no secret, and
# no password is passed on a command line (apksigner reads them through its env: form).
#
# Usage:
#   powershell -ExecutionPolicy Bypass -File build.ps1         # build
#   powershell -ExecutionPolicy Bypass -File build.ps1 clean   # wipe build/ first
#
# Env for the sign step (all four are required):
#   LH_KEYSTORE   path to your own keystore
#   LH_KS_PASS    keystore password
#   LH_KEY_PASS   key password
#   LH_KEY_ALIAS  key alias
#
# No keystore? Use tools\check.ps1 instead: it only compiles, it never packages or signs.
#
# Rules (learned from the old bash script):
#   * every external command redirects stdout+stderr to build/*.log; never pipe to tail
#     (a pipe would swallow the real exit code)
#   * check $LASTEXITCODE and the produced artifact after each step; otherwise exit 1
#   * SDK / JDK resolved from env vars first, then well-known local defaults
#   * ASCII only: Windows PowerShell 5.1 reads .ps1 as ANSI, non-ASCII breaks parsing
param([string]$cmd = '')

# NOTE: must stay 'Continue'. PS 5.1 + EAP=Stop turns any native stderr write into a
# terminating error (apksigner emits JDK warnings on stderr), which aborts a good build.
# Every external step below is therefore guarded by an explicit $LASTEXITCODE/artifact check.
$ErrorActionPreference = 'Continue'
$HERE = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $HERE

$APP_NAME = 'darkroom'
$VER_CODE = '66'
$VER_NAME = '0.5.66'

function Fail($msg) { Write-Host ('[!] ' + $msg) -ForegroundColor Red; exit 1 }
function Say($msg)  { Write-Host ''; Write-Host ('== ' + $msg + ' ==') -ForegroundColor Cyan }
function ShowLog($path, $n = 60) {
  if (Test-Path $path) { Write-Host ('--- ' + $path + ' ---') -ForegroundColor Yellow; Get-Content $path -Tail $n }
}

# ---------------- toolchain ----------------
$jdkCandidates = @()
if ($env:JAVA_HOME) { $jdkCandidates += $env:JAVA_HOME }
$jdkCandidates += 'C:\Program Files\Android\Android Studio\jbr'
$jdkCandidates += (Get-ChildItem 'C:\Program Files\Java' -Directory -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName })
$localTools = Join-Path (Split-Path -Parent (Split-Path -Parent $HERE)) '_toolchain'
if (Test-Path $localTools) {
  $portable = Get-ChildItem -LiteralPath $localTools -Directory -Filter 'jdk-17*' -Recurse -ErrorAction SilentlyContinue | Where-Object { Test-Path (Join-Path $_.FullName 'bin\javac.exe') } | Select-Object -First 1
  if ($portable) { $jdkCandidates += $portable.FullName }
}

$JH = $null
foreach ($d in $jdkCandidates) {
  if ($d -and (Test-Path (Join-Path $d 'bin\javac.exe'))) { $JH = $d; break }
}
if (-not $JH) { Fail 'no JDK (javac) found; set JAVA_HOME' }
$JAVAC = Join-Path $JH 'bin\javac.exe'
$JARTOOL = Join-Path $JH 'bin\jar.exe'
if (-not (Test-Path $JARTOOL)) { Fail ('missing jar tool: ' + $JARTOOL) }

$sdkCandidates = @()
if ($env:ANDROID_HOME) { $sdkCandidates += $env:ANDROID_HOME }
if ($env:ANDROID_SDK_ROOT) { $sdkCandidates += $env:ANDROID_SDK_ROOT }
$sdkCandidates += (Join-Path $env:LOCALAPPDATA 'Android\Sdk')
$sdkCandidates += 'E:\android-sdk'

$SDK = $null
foreach ($d in $sdkCandidates) {
  if ($d -and (Test-Path (Join-Path $d 'build-tools'))) { $SDK = $d; break }
}
if (-not $SDK) { Fail 'no Android SDK (build-tools) found; set ANDROID_HOME' }

$btVer = Get-ChildItem (Join-Path $SDK 'build-tools') -Directory | Sort-Object { [version]($_.Name -replace '[^0-9.]','') } | Select-Object -Last 1
if (-not $btVer) { Fail 'build-tools is empty' }
$BT = $btVer.FullName

$platVer = Get-ChildItem (Join-Path $SDK 'platforms') -Directory | Sort-Object Name | Select-Object -Last 1
if (-not $platVer) { Fail 'platforms is empty' }
$AJAR = Join-Path $platVer.FullName 'android.jar'
if (-not (Test-Path $AJAR)) { Fail ('missing android.jar: ' + $AJAR) }
# aapt2 (native, C++) cannot stat paths with non-ASCII characters on Windows.
# If your SDK lives under such a path, make an ASCII junction and point ANDROID_HOME at it:
#   cmd /c mklink /J D:\toolchain\sdk <real sdk path>
if ($SDK -match '[^\x00-\x7F]') {
  Fail 'SDK path contains non-ASCII characters; aapt2 cannot stat such paths. Create an ASCII junction and set ANDROID_HOME to it.'
}

function BTool($name) {
  foreach ($cand in @($name, ($name + '.exe'), ($name + '.bat'))) {
    $p = Join-Path $BT $cand
    if (Test-Path $p) { return $p }
  }
  Fail ('tool not found: ' + $name + ' in ' + $BT)
}
$AAPT2     = BTool 'aapt2'
$ZIPALIGN  = BTool 'zipalign'
$D8        = BTool 'd8'
$APKSIGNER = BTool 'apksigner'

Write-Host ('[i] java       : ' + $JAVAC)
Write-Host ('[i] build-tools: ' + $BT)
Write-Host ('[i] android.jar: ' + $AJAR)

# ---------------- clean ----------------
if ($cmd -eq 'clean') { Say 'clean'; if (Test-Path build) { Remove-Item -Recurse -Force build } }
New-Item -ItemType Directory -Force -Path build, build/gen, build/classes, build/dex | Out-Null

# ---------------- 1. resources ----------------
Say '1/6 aapt2 compile'
Remove-Item -Force build/res.zip -ErrorAction SilentlyContinue
& $AAPT2 compile --dir res -o build/res.zip > build/aapt2c.log 2>&1
if ($LASTEXITCODE -ne 0) { ShowLog build/aapt2c.log; Fail 'aapt2 compile failed' }
if (-not (Test-Path build/res.zip)) { Fail 'aapt2 compile produced no res.zip' }
if ((Get-Item build/res.zip).Length -eq 0) { Fail 'res.zip is empty' }

Say '2/6 aapt2 link'
Remove-Item -Force build/base.apk -ErrorAction SilentlyContinue
& $AAPT2 link -o build/base.apk -I $AJAR --manifest AndroidManifest.xml -R build/res.zip --java build/gen --min-sdk-version 29 --target-sdk-version 34 --version-code $VER_CODE --version-name $VER_NAME --auto-add-overlay > build/aapt2l.log 2>&1
if ($LASTEXITCODE -ne 0) { ShowLog build/aapt2l.log; Fail 'aapt2 link failed' }
if (-not (Test-Path build/base.apk)) { Fail 'aapt2 link produced no base.apk' }

# ---------------- 3. javac ----------------
Say '3/6 javac'
Remove-Item -Recurse -Force build/classes -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path build/classes | Out-Null
$SRCS = @()
$SRCS += (Get-ChildItem -Recurse -Filter *.java src | ForEach-Object { $_.FullName })
$SRCS += (Get-ChildItem -Recurse -Filter *.java build/gen | ForEach-Object { $_.FullName })
if ($SRCS.Count -eq 0) { Fail 'no .java sources' }
$ZXINGJAR = Join-Path $HERE 'libs\zxing-core.jar'
$CP = @($AJAR)
if (Test-Path $ZXINGJAR) { $CP += $ZXINGJAR }
$CPSTR = $CP -join ';'
& $JAVAC -nowarn -source 8 -target 8 -encoding UTF-8 -classpath $CPSTR -d build/classes @SRCS > build/javac.log 2>&1
if ($LASTEXITCODE -ne 0) { ShowLog build/javac.log 80; Fail 'javac failed' }
$nclass = (Get-ChildItem -Recurse -Filter *.class build/classes | Measure-Object).Count
if ($nclass -eq 0) { Fail 'javac produced no class' }
Write-Host ('    classes: ' + $nclass)

# ---------------- 4. d8 ----------------
Say '4/6 d8'
Remove-Item -Recurse -Force build/dex -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path build/dex | Out-Null
# d8 refuses a directory of loose classes on Windows once it grows past the 32K path limit,
# so the classes are packed into a jar first.
Write-Host ('JARTOOL=[' + $JARTOOL + '] JAVAC=[' + $JAVAC + '] JH=[' + $JH + ']')
$CLSJAR = Join-Path (Resolve-Path build).Path 'classes-0522.jar'
Remove-Item -Force $CLSJAR -ErrorAction SilentlyContinue
& $JARTOOL cf $CLSJAR -C build/classes . > build/jar.log 2>&1
if ($LASTEXITCODE -ne 0) { ShowLog build/jar.log; Fail 'jar failed' }
$D8IN = @($CLSJAR)
$ORTJAR = Join-Path $HERE 'libs\onnxruntime.jar'
if (Test-Path $ORTJAR) { $D8IN += $ORTJAR }
if (Test-Path $ZXINGJAR) { $D8IN += $ZXINGJAR }
& $D8 --lib $AJAR --min-api 29 --output build/dex @D8IN > build/d8.log 2>&1
if ($LASTEXITCODE -ne 0) { ShowLog build/d8.log; Fail 'd8 failed' }
if (-not (Test-Path build/dex/classes.dex)) { ShowLog build/d8.log; Fail 'd8 exit 0 but no classes.dex' }
Write-Host ('    dex: ' + (Get-Item build/dex/classes.dex).Length + ' B')

# ---------------- 5. assemble ----------------
Say '5/6 assemble apk'
Copy-Item build/base.apk build/unsigned.apk -Force
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zipPath = (Resolve-Path build/unsigned.apk).Path
$zip = [System.IO.Compression.ZipFile]::Open($zipPath, 'Update')
$oldEntry = $zip.GetEntry('classes.dex')
if ($oldEntry) { $oldEntry.Delete() }
$dexPath = (Resolve-Path build/dex/classes.dex).Path
$null = [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $dexPath, 'classes.dex', [System.IO.Compression.CompressionLevel]::Optimal)
if (Test-Path assets) {
  $aroot = (Resolve-Path assets).Path
  $assetFiles = Get-ChildItem -Recurse -File assets
  foreach ($f in $assetFiles) {
    $rel = $f.FullName.Substring($aroot.Length + 1).Replace('\', '/')
    $entry = 'assets/' + $rel
    $oldEntry = $zip.GetEntry($entry)
    if ($oldEntry) { $oldEntry.Delete() }
    $null = [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $f.FullName, $entry, [System.IO.Compression.CompressionLevel]::NoCompression)
  }
}
if (Test-Path lib) {
  $lroot = (Resolve-Path lib).Path
  $libFiles = Get-ChildItem -Recurse -File lib
  foreach ($f in $libFiles) {
    $rel = $f.FullName.Substring($lroot.Length + 1).Replace('\', '/')
    $entry = 'lib/' + $rel
    $oldEntry = $zip.GetEntry($entry)
    if ($oldEntry) { $oldEntry.Delete() }
    $null = [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $f.FullName, $entry, [System.IO.Compression.CompressionLevel]::NoCompression)
  }
}
$zip.Dispose()
Remove-Item -Force build/aligned.apk -ErrorAction SilentlyContinue
& $ZIPALIGN -f 4 build/unsigned.apk build/aligned.apk > build/zipalign.log 2>&1
if ($LASTEXITCODE -ne 0) { ShowLog build/zipalign.log; Fail 'zipalign failed' }

# ---------------- 6. sign ----------------
Say '6/6 sign'
$KS = $env:LH_KEYSTORE
if (-not $KS) { $KS = Join-Path $HERE 'fish.keystore' }
if (-not $KS -or -not (Test-Path $KS)) { Fail 'missing keystore: set LH_KEYSTORE (this kit ships no keystore)' }
if (-not $env:LH_KS_PASS)   { Fail 'missing env LH_KS_PASS (keystore password)' }
if (-not $env:LH_KEY_PASS)  { Fail 'missing env LH_KEY_PASS (key password)' }
if (-not $env:LH_KEY_ALIAS) { Fail 'missing env LH_KEY_ALIAS (key alias)' }
$OUT = Join-Path $HERE ($APP_NAME + '-' + $VER_NAME + '.apk')
Remove-Item -Force $OUT -ErrorAction SilentlyContinue
& $APKSIGNER sign --ks $KS --ks-pass env:LH_KS_PASS --key-pass env:LH_KEY_PASS --ks-key-alias $env:LH_KEY_ALIAS --min-sdk-version 29 --out $OUT build/aligned.apk > build/sign.log 2>&1
if ($LASTEXITCODE -ne 0) { ShowLog build/sign.log; Fail 'apksigner failed' }
if (-not (Test-Path $OUT)) { Fail 'no output apk after signing' }
if ((Get-Item $OUT).Length -eq 0) { Fail 'signed apk is empty' }

& $APKSIGNER verify --print-certs $OUT > build/verify.log 2>&1
if ($LASTEXITCODE -ne 0) { ShowLog build/verify.log; Fail 'apksigner verify failed' }

Say 'done'
Write-Host ('    apk : ' + $OUT)
Write-Host ('    size: ' + (Get-Item $OUT).Length + ' B')
Get-Content build/verify.log -TotalCount 4
