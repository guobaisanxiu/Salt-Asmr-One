# Salt ASMR One ????????SCII only??indows PowerShell 5.1 ?????BOM ??UTF-8 ??ANSI??#
# ??? src/test/java ???????????????
#   HostAbiProbe          ??? ABI ???????????????????
#   AsmrJsonContractTest  JSON ???????????#   AsmrOfflineContractTest ??? HTTP fixture ???
#   AsmrApiLiveProbe      ??? ASMR.ONE API ????????????
#   PluginHarnessTest     ??????/??????
#
# ?????#   ./verify.ps1
#   ./verify.ps1 -SkipLive      # ??????????????
param(
    [string]$SaltHome = '',
    [string]$JdkHome = '',
    [switch]$SkipLive
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot

function Resolve-SaltHome {
    if ($SaltHome) { return [System.IO.Path]::GetFullPath($SaltHome) }
    $candidates = @(
        'C:\Program Files (x86)\Steam\steamapps\common\Salt Player for Windows',
        'C:\Program Files\Steam\steamapps\common\Salt Player for Windows',
        'D:\SteamLibrary\steamapps\common\Salt Player for Windows',
        'E:\SteamLibrary\steamapps\common\Salt Player for Windows'
    )
    foreach ($candidate in $candidates) {
        if (Test-Path -LiteralPath (Join-Path $candidate 'app')) { return [System.IO.Path]::GetFullPath($candidate) }
    }
    throw 'Salt Player installation not found; pass -SaltHome.'
}

function Resolve-JdkHome {
    if ($JdkHome) { return [System.IO.Path]::GetFullPath($JdkHome) }
    $local = Get-ChildItem -LiteralPath (Join-Path $root '.tools/jdk') -Directory -ErrorAction SilentlyContinue |
        Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin/javac.exe') } |
        Select-Object -First 1
    if ($local) { return $local.FullName }
    throw 'JDK 25 not found; pass -JdkHome.'
}

$salt = Resolve-SaltHome
$jdk = Resolve-JdkHome
$javac = Join-Path $jdk 'bin/javac.exe'
$java = Join-Path $jdk 'bin/java.exe'

$appDir = Join-Path $salt 'app'
$cfg = @(Get-ChildItem -LiteralPath $appDir -Filter '*.cfg')[0]
$cfgText = Get-Content -LiteralPath $cfg.FullName -Raw
if ($cfgText -notmatch '(?m)^app\.classpath=\$APPDIR[\\/](.+)\r?$') { throw 'Host cfg has no app.classpath' }
$hostPackage = [System.IO.Path]::GetFullPath((Join-Path $appDir $Matches[1].Trim()))

$classes = Join-Path $root 'build/classes'
$tests = Join-Path $root 'build/test-classes'
if (-not (Test-Path -LiteralPath $classes)) { throw 'build/classes missing; run ./build.ps1 first' }
if (Test-Path -LiteralPath $tests) { Remove-Item -LiteralPath $tests -Recurse -Force }
New-Item -ItemType Directory -Path $tests -Force | Out-Null

$testSources = @(Get-ChildItem -LiteralPath (Join-Path $root 'src/test/java') -Filter '*.java' -Recurse | ForEach-Object { $_.FullName })
if ($testSources.Count -eq 0) { throw 'No test sources found' }
Write-Host "Compiling $($testSources.Count) test sources..."
$testClasspath = "$classes;$hostPackage"
& $javac --release 25 -encoding UTF-8 -proc:none -cp $testClasspath -d $tests @testSources
if ($LASTEXITCODE -ne 0) { throw 'Test compilation failed' }

$runClasspath = "$tests;$classes;$hostPackage"
$probes = @(
    @{ Name = 'HostAbiProbe'; Class = 'io.github.saltasmr.test.HostAbiProbe'; Live = $false },
    @{ Name = 'AsmrJsonContractTest'; Class = 'io.github.saltasmr.test.AsmrJsonContractTest'; Live = $false },
    @{ Name = 'AsmrOfflineContractTest'; Class = 'io.github.saltasmr.test.AsmrOfflineContractTest'; Live = $false },
    @{ Name = 'AsmrProxyContractTest'; Class = 'io.github.saltasmr.test.AsmrProxyContractTest'; Live = $false },
    @{ Name = 'AsmrAuthContractTest'; Class = 'io.github.saltasmr.test.AsmrAuthContractTest'; Live = $false },
    @{ Name = 'LyricsConverterContractTest'; Class = 'io.github.saltasmr.test.LyricsConverterContractTest'; Live = $false },
    @{ Name = 'LyricsManualSelectionContractTest'; Class = 'io.github.saltasmr.test.LyricsManualSelectionContractTest'; Live = $false },
    @{ Name = 'LyricsLocalOfflineContractTest'; Class = 'io.github.saltasmr.test.LyricsLocalOfflineContractTest'; Live = $false },
    @{ Name = 'DetailCacheContractTest'; Class = 'io.github.saltasmr.test.DetailCacheContractTest'; Live = $false },
    @{ Name = 'NativeUiAbiProbe'; Class = 'io.github.saltasmr.test.NativeUiAbiProbe'; Live = $false },
    @{ Name = 'AsmrApiLiveProbe'; Class = 'io.github.saltasmr.test.AsmrApiLiveProbe'; Live = $true },
    @{ Name = 'AsmrLoginLiveProbe'; Class = 'io.github.saltasmr.test.AsmrLoginLiveProbe'; Live = $true },
    @{ Name = 'AsmrLyricsLiveProbe'; Class = 'io.github.saltasmr.test.AsmrLyricsLiveProbe'; Live = $true },
    @{ Name = 'PluginHarnessTest'; Class = 'io.github.saltasmr.test.PluginHarnessTest'; Live = $false }
)

$failures = New-Object System.Collections.Generic.List[string]
foreach ($probe in $probes) {
    if ($probe.Live -and $SkipLive) { Write-Host "[SKIP] $($probe.Name) (live network)"; continue }
    $testClassFile = Join-Path $tests (($probe.Class -replace '\.', '/') + '.class')
    if (-not (Test-Path -LiteralPath $testClassFile)) { Write-Host "[SKIP] $($probe.Name) (class not present)"; continue }
    Write-Host ''
    Write-Host "===== $($probe.Name) ====="
    $jvmArgs = @('-Dfile.encoding=UTF-8', '--enable-native-access=ALL-UNNAMED', '-Djava.awt.headless=true', '-cp', $runClasspath, $probe.Class)
    if ($probe.Name -eq 'PluginHarnessTest') {
        $jvmArgs = @('-Dfile.encoding=UTF-8', '-Djava.awt.headless=true', '-cp', $runClasspath, $probe.Class)
    }
    & $java @jvmArgs
    $code = $LASTEXITCODE
    if ($code -ne 0) {
        Write-Host "[FAIL] $($probe.Name) exit=$code"
        $failures.Add($probe.Name) | Out-Null
    } else {
        Write-Host "[PASS] $($probe.Name)"
    }
}

Write-Host ''
if ($failures.Count -gt 0) {
    Write-Host "FAILED: $($failures -join ', ')"
    exit 1
}
Write-Host 'ALL CHECKS PASSED'

exit 0


