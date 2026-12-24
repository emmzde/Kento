<#
.SYNOPSIS
  Verify an APK intended for a normal Android installer. Does not install, sign or publish it.
.EXAMPLE
  .\tools\Test-KentoPackage.ps1 -Apk .\dist\Kento.apk -Reference .\dist\Kento-0.6.0-release.apk
.EXAMPLE
  .\tools\Test-KentoPackage.ps1 -Apk .\app\build\outputs\apk\qa\app-qa.apk -Variant qa
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Apk,
    [ValidateSet('release', 'qa', 'trial')][string]$Variant = 'release',
    [string]$Reference = '',
    [string]$BuildTools = ''
)
$ErrorActionPreference = 'Stop'
if (-not $BuildTools) {
    $sdk = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, "$env:LOCALAPPDATA\Android\Sdk", 'C:\Android\sdk') |
        Where-Object { $_ -and (Test-Path -LiteralPath (Join-Path $_ 'build-tools\36.0.0\aapt.exe')) } |
        Select-Object -First 1
    if (-not $sdk) { throw 'Set -BuildTools to the Android SDK build-tools directory.' }
    $BuildTools = Join-Path $sdk 'build-tools\36.0.0'
}
$aapt = Join-Path $BuildTools 'aapt.exe'
$signer = Join-Path $BuildTools 'apksigner.bat'
$alignment = Join-Path $BuildTools 'zipalign.exe'
Add-Type -AssemblyName System.IO.Compression.FileSystem

function Read-Package([string]$Path) {
    $badging = & $aapt dump badging $Path
    if ($LASTEXITCODE) { throw 'aapt could not read the APK.' }
    $package = $badging | Where-Object { $_ -like 'package:*' } | Select-Object -First 1
    if ($package -notmatch "name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'") {
        throw 'Missing package information.'
    }
    $id = $Matches[1]; $code = [long]$Matches[2]; $version = $Matches[3]
    $signing = & $signer verify --print-certs $Path
    if ($LASTEXITCODE) { throw 'apksigner could not verify the APK.' }
    $cert = @($signing | ForEach-Object {
        if ($_ -match '^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})$') { $Matches[1].ToUpperInvariant() }
    })
    if ($cert.Count -ne 1) { throw 'Expected exactly one signing certificate.' }
    [pscustomobject]@{ Id=$id; Code=$code; Version=$version; Certificate=$cert[0]; Badging=$badging }
}

$file = (Resolve-Path -LiteralPath $Apk).Path
$info = Read-Package $file
$expected = if ($Variant -eq 'release') { 'dev.kento.app' } else { "dev.kento.app.$Variant" }
if ($info.Id -ne $expected) { throw "Wrong application ID for $Variant." }
$source = Get-Content -LiteralPath (Join-Path $PSScriptRoot '..\app\build.gradle.kts') -Raw -Encoding UTF8
if ($source -notmatch 'versionName\s*=\s*"([^"]+)"' -or $info.Version -ne $Matches[1]) {
    throw 'APK versionName differs from this checkout.'
}
if ($source -notmatch 'versionCode\s*=\s*(\d+)' -or $info.Code -ne [long]$Matches[1]) {
    throw 'APK versionCode differs from this checkout.'
}
$manifest = & $aapt dump xmltree $file AndroidManifest.xml
if ($LASTEXITCODE -or -not $manifest) { throw 'Cannot read packaged AndroidManifest.xml.' }
$problems = [Collections.Generic.List[string]]::new()
foreach ($sdkField in @(@('minSdk', 'sdkVersion'), @('targetSdk', 'targetSdkVersion'))) {
    $setting = $sdkField[0]; $badgingField = $sdkField[1]
    if ($source -notmatch "(?m)^\s*$setting\s*=\s*(\d+)\s*$") { throw "Cannot find $setting in the app module." }
    $value = $Matches[1]
    if ($info.Badging -notcontains ("{0}:'{1}'" -f $badgingField,$value)) { $problems.Add("Unexpected $setting in the APK.") }
    else { "$setting=$value" }
}
$label = switch ($Variant) { 'qa' { 'Kento QA' }; 'trial' { 'Kento Trial' }; default { 'Kento' } }
if ($info.Badging -notcontains "application-label:'$label'") { $problems.Add("Expected launcher label: $label") }
if (-not ($info.Badging -match "^launchable-activity: name='dev\.kento\.app\.MainActivity'")) { $problems.Add('No Kento launcher activity.') }
if ($Variant -ne 'qa' -and ($manifest -match 'dev\.kento\.app\.(QaPcmEngine|BenchReceiver)')) { $problems.Add('Test component in optimized build.') }
& $alignment -c -P 16 4 $file | Out-Null
if ($LASTEXITCODE) { $problems.Add('APK ZIP alignment check failed.') }
$flags = @($manifest | Where-Object { $_ -match 'android:(testOnly|debuggable|isSplitRequired)\(' -and $_ -notmatch '\)0x0+$' })
if ($flags -match 'android:testOnly') { $problems.Add('android:testOnly is set. Do not distribute this test-only APK.') }
if ($flags -match 'android:isSplitRequired') { $problems.Add('This APK requires other splits.') }
if ($Variant -ne 'qa' -and ($flags -match 'android:debuggable')) { $problems.Add('Optimized build is debuggable.') }
foreach ($line in $manifest) {
    if ($line -match 'android:authorities\([^)]*\)="([^"]+)"' -and -not $Matches[1].StartsWith($expected + '.')) {
        $problems.Add('A content provider authority does not use the application ID.')
    }
}
$zip = [IO.Compression.ZipFile]::OpenRead($file)
try {
    $abis = @('arm64-v8a','armeabi-v7a')
    if ($Variant -eq 'qa') { $abis += 'x86_64' }
    $actualAbis = @($zip.Entries | ForEach-Object {
        if ($_.FullName -match '^lib/([^/]+)/[^/]+\.so$') { $Matches[1] }
    } | Sort-Object -Unique)
    if (-not $actualAbis.Count -or (Compare-Object -ReferenceObject $abis -DifferenceObject $actualAbis)) {
        $problems.Add("Unexpected set of ABIs: $($actualAbis -join ', ')")
    }
    $required = @('assets/knowledge/models.json', 'assets/licenses/models.dev.license.txt',
        'assets/licenses/litellm.license.txt', 'assets/licenses/mermaid/mermaid.txt', 'assets/diagram.js')
    if ($Variant -ne 'qa') { $required += @('assets/dexopt/baseline.prof', 'assets/dexopt/baseline.profm') }
    if (-not ($zip.Entries.FullName -match '^assets/mermaid-[0-9.]+min\.js$')) { $problems.Add('Mermaid runtime not packaged.') }
    foreach ($abi in $abis) {
        foreach ($lib in 'libkento_speech.so','libtesseract.so','libleptonica.so','libdatastore_shared_counter.so',
                'libandroidx.graphics.path.so','libjpeg.so','libpngx.so') {
            $required += "lib/$abi/$lib"
        }
    }
    foreach ($item in $required) {
        $entry = $zip.GetEntry($item)
        if (-not $entry -or $entry.Length -eq 0) { $problems.Add("Missing APK entry: $item") }
    }
    if ($zip.Entries.FullName -match '(^|/)(\.env(\..*)?|[^/]*\.(jks|keystore)|keystore\.properties|local\.properties)$') {
        $problems.Add('Local configuration file packaged in APK.')
    }
} finally { $zip.Dispose() }
if ($Reference) {
    $old = Read-Package (Resolve-Path -LiteralPath $Reference).Path
    if ($old.Id -ne $info.Id -or $old.Certificate -ne $info.Certificate) { $problems.Add('Reference package ID or signer differs.') }
    if ($old.Code -gt $info.Code) { $problems.Add('Reference APK is newer.') }
    if ($Variant -eq 'release' -and $old.Code -ge $info.Code) { $problems.Add('Release must increase versionCode.') }
    "Reference: $($old.Id) $($old.Version) ($($old.Code))"
}
"$($info.Id) $($info.Version) ($($info.Code))"
"Certificate SHA-256: $($info.Certificate)"
"APK SHA-256: $((Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash)"
"Bytes: $((Get-Item -LiteralPath $file).Length)"
if ($problems.Count) { throw ($problems -join '; ') }
"PASS: standalone manifest, launcher, signature, ZIP alignment, required assets and native libraries ($($abis -join ', '))."
"Installation and behavior on a device still require separate verification."
