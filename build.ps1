# Build glesbench4Android APKs with the Android SDK command-line tools.
#
# Requirements:
#   ANDROID_HOME (or ANDROID_SDK_ROOT) with build-tools and a platform jar
#   JDK 11+ (javac/jar/keytool/java on PATH or under JAVA_HOME)
#   Optional for arm64: ANDROID_NDK_HOME with clang (aarch64 cross build)
#
# Usage:
#   pwsh -File .\build.ps1 -Abi all
#   pwsh -File .\build.ps1 -Abi x64
#   pwsh -File .\build.ps1 -Abi arm64
param(
    [ValidateSet('all', 'x64', 'arm64')]
    [string]$Abi = 'all'
)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot

$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (-not $sdk -or -not (Test-Path $sdk)) {
    throw "Set ANDROID_HOME (or ANDROID_SDK_ROOT) to an Android SDK directory."
}

$btDir = Get-ChildItem (Join-Path $sdk 'build-tools') -Directory |
    Sort-Object Name | Select-Object -Last 1
if (-not $btDir) { throw "No build-tools found under $sdk\build-tools" }
$bt = $btDir.FullName

$platformJar = $env:ANDROID_PLATFORM_JAR
if (-not $platformJar) {
    $platDir = Get-ChildItem (Join-Path $sdk 'platforms') -Directory |
        Sort-Object Name | Select-Object -Last 1
    if (-not $platDir) { throw "No Android platform found under $sdk\platforms" }
    $platformJar = Join-Path $platDir.FullName 'android.jar'
}
if (-not (Test-Path $platformJar)) { throw "android.jar not found: $platformJar" }

function Resolve-Tool([string]$name) {
    $jdkHome = $env:JAVA_HOME
    if ($jdkHome) {
        $exe = Join-Path $jdkHome "bin\$name.exe"
        if (Test-Path $exe) { return $exe }
        $exe = Join-Path $jdkHome "bin\$name"
        if (Test-Path $exe) { return $exe }
    }
    $cmd = Get-Command $name -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    return $name
}
$javac = Resolve-Tool 'javac'
$jarExe = Resolve-Tool 'jar'
$java = Resolve-Tool 'java'
$keytool = Resolve-Tool 'keytool'

$aapt2 = Join-Path $bt 'aapt2.exe'
if (-not (Test-Path $aapt2)) { $aapt2 = Join-Path $bt 'aapt2' }
if (-not (Test-Path $aapt2)) { throw "aapt2 not found under $bt" }
$zipalign = Join-Path $bt 'zipalign.exe'
if (-not (Test-Path $zipalign)) { $zipalign = Join-Path $bt 'zipalign' }
if (-not (Test-Path $zipalign)) { throw "zipalign not found under $bt" }
$d8jar = Join-Path $bt 'lib\d8.jar'
$signerJar = Join-Path $bt 'lib\apksigner.jar'
if (-not (Test-Path $d8jar)) { throw "d8.jar not found under $bt\lib" }
if (-not (Test-Path $signerJar)) { throw "apksigner.jar not found under $bt\lib" }

$classes = Join-Path $root 'classes'
$dexDir = Join-Path $root 'dex'
New-Item -ItemType Directory -Force -Path $classes, $dexDir | Out-Null
Get-ChildItem $classes -Recurse -File | Remove-Item -Force -ErrorAction SilentlyContinue
Get-ChildItem $dexDir -Recurse -File | Remove-Item -Force -ErrorAction SilentlyContinue

$srcFiles = Get-ChildItem (Join-Path (Join-Path $root 'src') 'com\p0\glesbench') -Filter '*.java' |
    ForEach-Object { $_.FullName }
& $javac -source 1.8 -target 1.8 -bootclasspath $platformJar -d $classes $srcFiles
if ($LASTEXITCODE -ne 0) { throw "javac failed: $LASTEXITCODE" }

$classFiles = Get-ChildItem $classes -Recurse -Filter '*.class' | ForEach-Object { $_.FullName }
& $java -jar $d8jar --lib $platformJar --output $dexDir $classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed: $LASTEXITCODE" }
if (-not (Test-Path (Join-Path $dexDir 'classes.dex'))) { throw "classes.dex not produced" }

$compiled = Join-Path $root 'compiled.zip'
Remove-Item $compiled -Force -ErrorAction SilentlyContinue
& $aapt2 compile --dir (Join-Path $root 'res') -o $compiled
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed: $LASTEXITCODE" }

# Local debug keystore for verification builds (not committed).
$ks = $env:ANDROID_DEBUG_KEYSTORE
if (-not $ks) { $ks = Join-Path $root 'debug.keystore' }
if (-not (Test-Path $ks)) {
    & $keytool -genkeypair -keystore $ks -storepass android -keypass android `
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=Android Debug, O=Android, C=US"
    if ($LASTEXITCODE -ne 0) { throw "keytool failed: $LASTEXITCODE" }
}

function Build-LibArm64 {
    $ndk = $env:ANDROID_NDK_HOME
    if (-not $ndk) { $ndk = $env:ANDROID_NDK_ROOT }
    if (-not $ndk) { throw "Set ANDROID_NDK_HOME (or ANDROID_NDK_ROOT) to build the arm64 APK." }
    $clang = Get-ChildItem $ndk -Recurse -Filter 'clang.exe' -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -match 'windows|bin' } | Select-Object -First 1 -ExpandProperty FullName
    if (-not $clang) {
        $clang = Get-ChildItem $ndk -Recurse -Filter 'clang' -ErrorAction SilentlyContinue |
            Where-Object { $_.FullName -match 'bin' } | Select-Object -First 1 -ExpandProperty FullName
    }
    if (-not $clang) { throw "clang not found under $ndk" }
    $outDir = Join-Path $root 'build\arm64\lib\arm64-v8a'
    New-Item -ItemType Directory -Force -Path $outDir | Out-Null
    $so = Join-Path $outDir 'libp0arch.so'
    $c = Join-Path $root 'native\p0arch.c'
    & $clang --target=aarch64-linux-android24 -fPIC -O2 -shared -nostdlib `
        '-Wl,-soname,libp0arch.so' -o $so $c
    if ($LASTEXITCODE -ne 0) { throw "clang arm64 failed: $LASTEXITCODE" }
    $so
}

function Build-Apk([string]$name, [string]$outName, [bool]$arm64) {
    $unsigned = Join-Path $root "$outName-unsigned.apk"
    $linkArgs = @('link', '-o', $unsigned, '--manifest', (Join-Path $root 'AndroidManifest.xml'),
        '-I', $platformJar, $compiled, '--min-sdk-version', '24', '--target-sdk-version', '30')
    if ($arm64) {
        $linkArgs += @('--rename-manifest-package', 'com.p0.glesbench.arm64',
            '--version-code', '2', '--version-name', '1.0-arm64')
    } else {
        $linkArgs += @('--version-code', '1', '--version-name', '1.0')
    }
    & $aapt2 @linkArgs
    if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed ($name): $LASTEXITCODE" }

    Push-Location $dexDir
    & $jarExe uf $unsigned classes.dex
    if ($LASTEXITCODE -ne 0) { Pop-Location; throw "jar uf classes.dex failed: $LASTEXITCODE" }
    Pop-Location

    if ($arm64) {
        [void](Build-LibArm64)
        $stage = Join-Path $root 'build\arm64'
        Push-Location $stage
        & $jarExe uf $unsigned 'lib/arm64-v8a/libp0arch.so'
        if ($LASTEXITCODE -ne 0) { Pop-Location; throw "jar uf libp0arch.so failed: $LASTEXITCODE" }
        Pop-Location
    }

    $aligned = Join-Path $root "$outName-aligned.apk"
    & $zipalign -f 4 $unsigned $aligned
    if ($LASTEXITCODE -ne 0) { throw "zipalign failed ($name): $LASTEXITCODE" }

    $out = Join-Path $root $outName
    & $java -jar $signerJar sign --ks $ks --ks-pass pass:android --key-pass pass:android `
        --out $out $aligned
    if ($LASTEXITCODE -ne 0) { throw "apksigner failed ($name): $LASTEXITCODE" }
    & $java -jar $signerJar verify $out
    if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed ($name): $LASTEXITCODE" }
    Write-Output "BUILD-OK $out ($((Get-Item $out).Length) bytes)"
}

if ($Abi -eq 'all' -or $Abi -eq 'x64') { Build-Apk 'x64' 'p0glesbench.apk' $false }
if ($Abi -eq 'all' -or $Abi -eq 'arm64') { Build-Apk 'arm64' 'p0glesbench-arm64.apk' $true }