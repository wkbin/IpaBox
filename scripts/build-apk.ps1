# SPDX-License-Identifier: GPL-3.0-or-later
param(
    [string]$UpstreamApk = "c:\work2\iDroid\build\apk\upstream\iDroid-1266b87.apk",
    [string]$GpuNativeDir = "c:\work2\iDroid\build\opt-native",
    [string]$DaemonBin = "c:\work2\IpaBox\build\guest\ipabox-daemon"
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'

$NativeDir = Join-Path $Root "build\native"
$OutApk = Join-Path $Root "build\apk\IpaBox-v0.3.1.apk"

if (!(Test-Path "$NativeDir\libipaboxpanel.so") -or !(Test-Path "$NativeDir\libipaboxrelay.so")) {
    throw "Missing build/native/*.so; run scripts/build-native.sh in WSL first."
}
if (!(Test-Path $UpstreamApk)) { throw "Missing UpstreamApk: $UpstreamApk" }
if (!(Test-Path "$GpuNativeDir\libreims_vgpu.so")) { throw "Missing GpuNativeDir: $GpuNativeDir" }

$GradleCmd = Join-Path $Root "gradlew.bat"
if (!(Test-Path $GradleCmd)) {
    $GradleCmd = Get-ChildItem "$env:USERPROFILE\.gradle\wrapper\dists\gradle-9.8.1-bin\*\gradle-9.8.1\bin\gradle.bat" -ErrorAction SilentlyContinue |
        Select-Object -First 1 -ExpandProperty FullName
}
if (!$GradleCmd -or !(Test-Path $GradleCmd)) {
    throw "Could not find gradlew.bat or cached Gradle 9.8.1 binary."
}

Push-Location $Root
try {
    & $GradleCmd --no-daemon ":app:assembleDebug" `
        "-Pipabox.upstreamApk=$UpstreamApk" `
        "-Pipabox.gpuNativeDir=$GpuNativeDir" `
        "-Pipabox.nativeDir=$NativeDir" `
        "-Pipabox.daemonBin=$DaemonBin"
    if ($LASTEXITCODE -ne 0) { throw "Gradle :app:assembleDebug failed" }
} finally {
    Pop-Location
}

$BuiltApk = Join-Path $Root "app\build\outputs\apk\debug\app-debug.apk"
if (!(Test-Path $BuiltApk)) { throw "Expected APK not found: $BuiltApk" }
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $OutApk) | Out-Null
Copy-Item -Force $BuiltApk $OutApk
Write-Output "Built $OutApk"
