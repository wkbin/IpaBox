# SPDX-License-Identifier: GPL-3.0-or-later
param(
    [string]$UpstreamApk = "c:\work2\iDroid\build\apk\upstream\iDroid-1266b87.apk",
    [string]$GpuNativeDir = "c:\work2\iDroid\build\opt-native",
    [string]$DaemonBin = "c:\work2\IpaBox\build\guest\ipabox-daemon"
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
$SDK = 'C:\Users\wangk\AppData\Local\Android\Sdk'
$BT = "$SDK\build-tools\36.0.0"
$JAR = "$SDK\platforms\android-36\android.jar"
$JBR = "$env:JAVA_HOME\bin"

$Work = Join-Path $Root "build\apk\work"
$OutApk = Join-Path $Root "build\apk\IpaBox-v0.1.apk"
$NativeDir = Join-Path $Root "build\native"
$Keystore = Join-Path $Root "build\debug.keystore"

if (!(Test-Path "$NativeDir\libipaboxpanel.so") -or !(Test-Path "$NativeDir\libipaboxrelay.so")) {
    throw "Missing build/native/*.so; run scripts/build-native.sh in WSL first."
}
if (!(Test-Path $UpstreamApk)) { throw "Missing UpstreamApk: $UpstreamApk" }
if (!(Test-Path "$GpuNativeDir\libreims_vgpu.so")) { throw "Missing GpuNativeDir: $GpuNativeDir" }

if (Test-Path $Work) { Remove-Item -Recurse -Force $Work }
New-Item -ItemType Directory -Force -Path "$Work\classes", "$Work\dex", "$Work\gen" | Out-Null

& "$BT\aapt2.exe" compile --dir "$Root\app\res" -o "$Work\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed" }

& "$BT\aapt2.exe" link --debug-mode -o "$Work\base.apk" -I $JAR --manifest "$Root\app\AndroidManifest.xml" --java "$Work\gen" --version-code 1 --version-name '0.1.0' "$Work\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

$javaFiles = @(Get-ChildItem -Path "$Root\app\src", "$Work\gen" -Recurse -Filter '*.java' | ForEach-Object { $_.FullName })
Set-Content -Encoding ASCII -Path "$Work\sources.txt" -Value ($javaFiles | ForEach-Object { '"' + ($_ -replace '\\', '/') + '"' })
& "$JBR\javac.exe" --release 8 -Xlint:-options -cp $JAR -d "$Work\classes" "@$Work\sources.txt"
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

& "$JBR\jar.exe" cf "$Work\classes.jar" -C "$Work\classes" .
if ($LASTEXITCODE -ne 0) { throw "jar failed" }

& "$BT\d8.bat" --lib $JAR --min-api 26 --output "$Work\dex" "$Work\classes.jar"
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

function To-WslPath([string]$p) {
    $full = [System.IO.Path]::GetFullPath($p)
    $drive = $full.Substring(0, 1).ToLowerInvariant()
    $rest = $full.Substring(2) -replace '\\', '/'
    return "/mnt/$drive$rest"
}

$wslRepack = To-WslPath (Join-Path $Root "scripts\repack_apk.py")
$wslUp = To-WslPath $UpstreamApk
$wslBase = To-WslPath "$Work\base.apk"
$wslDex = To-WslPath "$Work\dex\classes.dex"
$wslNat = To-WslPath $NativeDir
$wslGpu = To-WslPath $GpuNativeDir
$wslLic = To-WslPath (Join-Path $Root "LICENSE")
$wslDaemon = To-WslPath $DaemonBin
$wslUnaligned = To-WslPath "$Work\unaligned.apk"

wsl -d Ubuntu -- python3 $wslRepack $wslUp $wslBase $wslDex $wslNat $wslGpu $wslLic $wslDaemon $wslUnaligned
if ($LASTEXITCODE -ne 0) { throw "repack_apk.py failed" }

& "$BT\zipalign.exe" -f -p 4 "$Work\unaligned.apk" "$Work\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

if (!(Test-Path $Keystore)) {
    & "$JBR\keytool.exe" -genkeypair -keystore $Keystore -storepass android -keypass android -alias debug -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=IpaBox debug" | Out-Null
}

& "$BT\apksigner.bat" sign --ks $Keystore --ks-pass pass:android --key-pass pass:android --out $OutApk "$Work\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

Write-Output "Built $OutApk"
