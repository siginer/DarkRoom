# build-lh.ps1 - thin wrapper: checks the toolchain / signing env vars, then runs build.ps1.
# SANITIZED COPY shipped in the porting kit: no machine-specific paths, no keystore path,
# no secrets. Set the variables yourself before calling it.
# ASCII only: Windows PowerShell 5.1 reads .ps1 as ANSI.
param([string]$cmd = '')
$ErrorActionPreference = 'Continue'
$HERE = Split-Path -Parent $MyInvocation.MyCommand.Path
if (-not $env:ANDROID_HOME -and -not $env:ANDROID_SDK_ROOT) {
  Write-Host '[i] ANDROID_HOME / ANDROID_SDK_ROOT not set; build.ps1 will try the local default'
}
if (-not $env:JAVA_HOME) {
  Write-Host '[i] JAVA_HOME not set; build.ps1 will try the local default'
}
if (-not $env:LH_KEYSTORE) {
  Write-Host '[i] LH_KEYSTORE not set; the sign step needs it (or a fish.keystore next to build.ps1)'
}
& (Join-Path $HERE 'build.ps1') $cmd
exit $LASTEXITCODE
