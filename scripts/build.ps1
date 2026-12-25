#requires -Version 5.1
<#
.SYNOPSIS
  VolKeep - reproducible native Windows build (JDK + Android SDK only, no Gradle).
.DESCRIPTION
  Tested with JDK 17+/25 and Android SDK build-tools 36.0.0 / platform android-36.
  Set ANDROID_HOME (or pass -AndroidHome) if the SDK is not in a standard location.
  Outputs build\VolKeep.apk and build\VolKeep-<version>.apk.
  Signing env vars (optional): VOLKEEP_KEYSTORE, VOLKEEP_STORE_PASS, VOLKEEP_KEY_ALIAS.
#>
[CmdletBinding()]
param(
    [string]$AndroidHome = "",
    [switch]$SkipTests
)

# Keep 'Continue' so harmless native-tool stderr notes (e.g. javac deprecation notes)
# don't turn into terminating PowerShell errors; every native exit code is checked below.
$ErrorActionPreference = "Continue"
$ScriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$Root = Split-Path -Parent $ScriptDir
Set-Location -LiteralPath $Root

function Fail([string]$Message) {
    Write-Host "ERROR: $Message" -ForegroundColor Red
    exit 1
}

function Invoke-Native {
    param([string]$Exe, [string[]]$ArgList)
    & $Exe @ArgList
    if ($LASTEXITCODE -ne 0) {
        throw "Command failed with exit code ${LASTEXITCODE}: $Exe $($ArgList -join ' ')"
    }
}

# 1. JDK tools on PATH
foreach ($tool in @("java", "javac", "jar", "keytool")) {
    if (-not (Get-Command $tool -ErrorAction SilentlyContinue)) {
        Fail "Cannot find '$tool'. Install JDK 17 or newer and add its bin directory to PATH."
    }
}

# 2. Locate Android SDK
if (-not $AndroidHome) {
    if ($env:ANDROID_HOME) { $AndroidHome = $env:ANDROID_HOME }
    elseif ($env:ANDROID_SDK_ROOT) { $AndroidHome = $env:ANDROID_SDK_ROOT }
}
if (-not $AndroidHome -or -not (Test-Path -LiteralPath $AndroidHome)) {
    foreach ($candidate in @(
        (Join-Path $env:LOCALAPPDATA "Android\Sdk"),
        (Join-Path $HOME "Android\Sdk"),
        (Join-Path $env:USERPROFILE "AppData\Local\Android\Sdk")
    )) {
        if ($candidate -and (Test-Path -LiteralPath $candidate)) { $AndroidHome = $candidate; break }
    }
}
if (-not $AndroidHome -or -not (Test-Path -LiteralPath $AndroidHome)) {
    Fail "Android SDK not found. Set ANDROID_HOME or pass -AndroidHome <path>."
}
Write-Host "Android SDK : $AndroidHome"

$btRoot = Join-Path $AndroidHome "build-tools"
if (-not (Test-Path -LiteralPath $btRoot)) { Fail "$btRoot does not exist. Install Android SDK build-tools." }
$bt = Get-ChildItem -LiteralPath $btRoot -Directory |
    Where-Object {
        (Test-Path (Join-Path $_.FullName "aapt2.exe")) -and
        (Test-Path (Join-Path $_.FullName "d8.bat")) -and
        (Test-Path (Join-Path $_.FullName "zipalign.exe")) -and
        (Test-Path (Join-Path $_.FullName "apksigner.bat"))
    } |
    Sort-Object { try { [version]$_.Name } catch { [version]"0.0" } } -Descending |
    Select-Object -First 1
if (-not $bt) { Fail "No usable build-tools under $btRoot (need aapt2, d8, zipalign, apksigner)." }
$aapt2 = Join-Path $bt.FullName "aapt2.exe"
$d8 = Join-Path $bt.FullName "d8.bat"
$zipalign = Join-Path $bt.FullName "zipalign.exe"
$apksigner = Join-Path $bt.FullName "apksigner.bat"
Write-Host "Build-tools : $($bt.FullName)"

$platformsRoot = Join-Path $AndroidHome "platforms"
$platform = Get-ChildItem -LiteralPath $platformsRoot -Directory |
    Where-Object { $_.Name -match "^android-\d+$" -and (Test-Path (Join-Path $_.FullName "android.jar")) } |
    Sort-Object { [int]($_.Name -replace "^android-", "") } -Descending |
    Select-Object -First 1
if (-not $platform) { Fail "No platforms\android-NN\android.jar found under $platformsRoot." }
$androidJar = Join-Path $platform.FullName "android.jar"
Write-Host "Platform    : $androidJar"

# 3. Clean intermediates (keep signing key)
New-Item -ItemType Directory -Force -Path build | Out-Null
foreach ($name in @("classes", "gen", "dex", "testclasses")) {
    $p = Join-Path "build" $name
    if (Test-Path -LiteralPath $p) { Remove-Item -LiteralPath $p -Recurse -Force }
    New-Item -ItemType Directory -Force -Path $p | Out-Null
}
foreach ($file in @("res.zip", "base-unsigned.apk", "unaligned.apk", "aligned.apk", "VolKeep.apk", "VolKeep.apk.idsig", "javac.log", "d8.log", "test.log", "sign.log")) {
    $p = Join-Path "build" $file
    if (Test-Path -LiteralPath $p) { Remove-Item -LiteralPath $p -Force }
}
Get-ChildItem -Path "build" -Filter "VolKeep-*.apk" -ErrorAction SilentlyContinue | Remove-Item -Force

# 4. Pure-Java unit tests
if (-not $SkipTests) {
    Write-Host "[1/6] Running pure-JVM unit tests..."
    Invoke-Native "javac" @("-encoding", "UTF-8", "-d", "build\testclasses",
        "src\indi\somebottle\volkeep\TimerEstimator.java",
        "test\indi\somebottle\volkeep\TimerEstimatorTest.java")
    Invoke-Native "java" @("-Dfile.encoding=UTF-8", "-cp", "build\testclasses",
        "indi.somebottle.volkeep.TimerEstimatorTest") | Out-File -Encoding utf8 "build\test.log"
    Get-Content -LiteralPath "build\test.log" -Tail 1
}

# 5. Resources + Java compile + dex
Write-Host "[2/6] Compiling resources with aapt2..."
Invoke-Native $aapt2 @("compile", "--dir", "res", "-o", "build\res.zip")

Write-Host "[3/6] Linking resources + generating R.java..."
Invoke-Native $aapt2 @("link", "-o", "build\base-unsigned.apk", "-I", $androidJar,
    "--manifest", "AndroidManifest.xml", "--java", "build\gen",
    "--min-sdk-version", "26", "--target-sdk-version", "31", "build\res.zip")

Write-Host "[4/6] Compiling Java sources..."
$javaFiles = @()
$javaFiles += Get-ChildItem -LiteralPath "src" -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
$javaFiles += Get-ChildItem -LiteralPath "build\gen" -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
& javac -encoding UTF-8 -source 8 -target 8 -Xlint:-options -bootclasspath $androidJar -d "build\classes" @javaFiles 2> "build\javac.log"
if ($LASTEXITCODE -ne 0) {
    Get-Content -LiteralPath "build\javac.log" | Write-Host
    throw "javac failed with exit code $LASTEXITCODE"
}

Write-Host "[5/6] Dexing with d8..."
$classFiles = @()
$classFiles += Get-ChildItem -LiteralPath "build\classes" -Recurse -Filter "*.class" | ForEach-Object { $_.FullName }
& $d8 --lib $androidJar --min-api 26 --output "build\dex" @classFiles > "build\d8.log" 2>&1
if ($LASTEXITCODE -ne 0) {
    Get-Content -LiteralPath "build\d8.log" | Write-Host
    throw "d8 failed with exit code $LASTEXITCODE"
}

# 6. Package, align, sign, verify
Write-Host "[6/6] Packaging, aligning and signing..."
Copy-Item -LiteralPath "build\base-unsigned.apk" -Destination "build\unaligned.apk" -Force
# jar.exe ships with the JDK and appends classes.dex to the APK zip.
Invoke-Native "jar" @("--update", "--file", "build\unaligned.apk", "-C", "build\dex", "classes.dex") | Out-Null
Invoke-Native $zipalign @("-f", "-p", "4", "build\unaligned.apk", "build\aligned.apk")

$keystore = if ($env:VOLKEEP_KEYSTORE) { $env:VOLKEEP_KEYSTORE } else { "build\volkeep.jks" }
$storePass = if ($env:VOLKEEP_STORE_PASS) { $env:VOLKEEP_STORE_PASS } else { "android" }
$keyAlias = if ($env:VOLKEEP_KEY_ALIAS) { $env:VOLKEEP_KEY_ALIAS } else { "volkeep" }
if (-not (Test-Path -LiteralPath $keystore)) {
    Write-Host "          No signing key found; generating local debug key: $keystore"
    $ksDir = Split-Path -Parent $keystore
    if ($ksDir -and -not (Test-Path -LiteralPath $ksDir)) { New-Item -ItemType Directory -Force -Path $ksDir | Out-Null }
    Invoke-Native "keytool" @("-genkeypair", "-keystore", $keystore, "-storepass", $storePass,
        "-keypass", $storePass, "-alias", $keyAlias, "-keyalg", "RSA", "-keysize", "2048",
        "-validity", "10000", "-dname", "CN=VolKeep Debug,O=VolKeep,C=CN") | Out-Null
}
& $apksigner sign --ks $keystore --ks-pass "pass:$storePass" --ks-key-alias $keyAlias --key-pass "pass:$storePass" --out "build\VolKeep.apk" "build\aligned.apk" > "build\sign.log" 2>&1
if ($LASTEXITCODE -ne 0) {
    Get-Content -LiteralPath "build\sign.log" | Write-Host
    throw "apksigner sign failed with exit code $LASTEXITCODE"
}
& $apksigner verify "build\VolKeep.apk" > $null 2>&1
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

$manifestText = Get-Content -LiteralPath "AndroidManifest.xml" -Raw -Encoding UTF8
$version = if ($manifestText -match 'android:versionName="([^"]+)"') { $Matches[1] } else { "unknown" }
$package = if ($manifestText -match 'package="([^"]+)"') { $Matches[1] } else { "unknown" }
Copy-Item -LiteralPath "build\VolKeep.apk" -Destination "build\VolKeep-$version.apk" -Force
$apkSize = [math]::Round((Get-Item -LiteralPath "build\VolKeep.apk").Length / 1KB)
Write-Host ""
Write-Host "BUILD OK" -ForegroundColor Green
Write-Host "  package : $package"
Write-Host "  version : $version"
Write-Host "  apk     : $(Join-Path $Root 'build\VolKeep.apk') ($apkSize KB)"
Write-Host "  also    : $(Join-Path $Root "build\VolKeep-$version.apk")"
Write-Host "  install : adb install -r build\VolKeep.apk"
