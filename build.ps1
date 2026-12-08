# Salt ASMR One build script (ASCII only: Windows PowerShell 5.1 reads UTF-8 without BOM as ANSI).
#
# Requires JDK 25 and a local Salt Player installation. The host class archive found via
# app/*.cfg `app.classpath` is used as the compile-time classpath only; host/API classes are
# never packaged. Output is a .spmod containing classes/ + META-INF/MANIFEST.MF.
#
# Usage:
#   ./build.ps1
#   ./build.ps1 -SaltHome 'D:\Salt' -JdkHome 'C:\jdk25'
#   ./build.ps1 -SkipCompile
param(
    [string]$SaltHome = '',
    [string]$JdkHome = '',
    [switch]$SkipCompile
)

$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$pluginId = 'io.github.saltasmr.asmrone'
$pluginName = 'Salt ASMR One'
$pluginVersion = '0.2.8'
$mainClass = 'io.github.saltasmr.plugin.AsmrPlugin'

function Resolve-SaltHome {
    if ($SaltHome) {
        if (-not (Test-Path -LiteralPath $SaltHome)) { throw "SaltHome not found: $SaltHome" }
        return [System.IO.Path]::GetFullPath($SaltHome)
    }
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
    if ($JdkHome) {
        if (-not (Test-Path -LiteralPath (Join-Path $JdkHome 'bin/javac.exe'))) { throw "Invalid JDK: $JdkHome" }
        return [System.IO.Path]::GetFullPath($JdkHome)
    }
    $local = Get-ChildItem -LiteralPath (Join-Path $root '.tools/jdk') -Directory -ErrorAction SilentlyContinue |
        Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin/javac.exe') } |
        Select-Object -First 1
    if ($local) { return $local.FullName }
    if ($env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin/javac.exe'))) {
        return [System.IO.Path]::GetFullPath($env:JAVA_HOME)
    }
    throw 'JDK 25 not found; pass -JdkHome (or place one under .tools/jdk).'
}

$salt = Resolve-SaltHome
$jdk = Resolve-JdkHome
$javac = Join-Path $jdk 'bin/javac.exe'
$java = Join-Path $jdk 'bin/java.exe'

$compilerVersion = & $javac -version 2>&1
if ($LASTEXITCODE -ne 0 -or "$compilerVersion" -notmatch '^javac (\d+)' -or [int]$Matches[1] -lt 25) {
    throw "JDK 25+ required, found: $compilerVersion"
}

$appDir = Join-Path $salt 'app'
$configs = @(Get-ChildItem -LiteralPath $appDir -Filter '*.cfg')
if ($configs.Count -ne 1) { throw "Expected exactly one *.cfg in app, found $($configs.Count)" }
$cfgText = Get-Content -LiteralPath $configs[0].FullName -Raw
if ($cfgText -notmatch '(?m)^app\.classpath=\$APPDIR[\\/](.+)\r?$') { throw 'Host cfg has no app.classpath' }
$hostPackage = [System.IO.Path]::GetFullPath((Join-Path $appDir $Matches[1].Trim()))
if (-not (Test-Path -LiteralPath $hostPackage)) { throw "Host class archive not found: $hostPackage" }

$buildDir = Join-Path $root 'build'
$classes = Join-Path $buildDir 'classes'
$libDir = Join-Path $buildDir 'libs'

if (-not $SkipCompile) {
    if (Test-Path -LiteralPath $classes) { Remove-Item -LiteralPath $classes -Recurse -Force }
    New-Item -ItemType Directory -Path $classes -Force | Out-Null

    $sources = @(Get-ChildItem -LiteralPath (Join-Path $root 'src/main/java') -Filter '*.java' -Recurse | ForEach-Object { $_.FullName })
    if ($sources.Count -eq 0) { throw 'No Java sources' }
    Write-Host "Compiling $($sources.Count) source files..."
    $javacArgs = @('--release', '25', '-encoding', 'UTF-8', '-proc:none', '-Xlint:-options', '-classpath', $hostPackage, '-d', $classes) + $sources
    & $javac @javacArgs
    if ($LASTEXITCODE -ne 0) { throw 'Compilation failed' }

    # Kotlin/Compose sources: only compiled when src/main/kotlin is non-empty. The Kotlin step
    # runs after javac so Java may reference Kotlin classes by name (reflection), never directly.
    $kotlinSources = @(Get-ChildItem -LiteralPath (Join-Path $root 'src/main/kotlin') -Filter '*.kt' -Recurse -ErrorAction SilentlyContinue | ForEach-Object { $_.FullName })
    if ($kotlinSources.Count -gt 0) {
        $toolchain = Join-Path $root '.tools/kotlin-2.4.0'
        $lockPath = Join-Path $root 'tools/kotlin-ui-toolchain.json'
        if (-not (Test-Path -LiteralPath $lockPath)) { throw 'Missing tools/kotlin-ui-toolchain.json' }
        $lock = Get-Content -LiteralPath $lockPath -Raw | ConvertFrom-Json
        $jars = New-Object System.Collections.Generic.List[string]
        $compileOnly = New-Object System.Collections.Generic.List[string]
        foreach ($item in $lock) {
            $path = Join-Path $toolchain $item.file
            if (-not (Test-Path -LiteralPath $path)) {
                throw "Missing Kotlin toolchain jar: $($item.file); run tools/setup-kotlin-toolchain.ps1"
            }
            $hash = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant()
            if ($hash -ne $item.sha256) { throw "Kotlin toolchain checksum mismatch: $($item.file)" }
            $jars.Add($path) | Out-Null
            if ($item.compileOnly -eq $true) { $compileOnly.Add($path) | Out-Null }
        }
        $composePlugin = Join-Path $toolchain 'kotlin-compose-compiler-plugin-embeddable-2.4.0.jar'
        $kotlinClasspath = (@($compileOnly) + @($classes, $hostPackage)) -join ';'
        Write-Host "Compiling $($kotlinSources.Count) Kotlin/Compose source files..."
        $kotlinArgs = @(
            '-Dfile.encoding=UTF-8', '-classpath', (($jars) -join ';'),
            'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
            '-no-stdlib', '-no-reflect', '-jvm-target', '25',
            '-module-name', 'saltasmr-native-ui',
            '-classpath', $kotlinClasspath,
            "-Xplugin=$composePlugin",
            '-d', $classes
        ) + $kotlinSources
        & $java @kotlinArgs
        if ($LASTEXITCODE -ne 0) { throw 'Kotlin/Compose compilation failed' }
    }

    # Copy resources file-by-file: '-LiteralPath' with a wildcard is a silent no-op in Windows
    # PowerShell 5.1, which previously produced a package without host profile / config JSON.
    $resources = Join-Path $root 'src/main/resources'
    if (Test-Path -LiteralPath $resources) {
        $resourceFiles = @(Get-ChildItem -LiteralPath $resources -Recurse -File)
        if ($resourceFiles.Count -eq 0) { throw 'src/main/resources has no files' }
        foreach ($file in $resourceFiles) {
            $relative = $file.FullName.Substring($resources.Length + 1)
            $target = Join-Path $classes $relative
            $targetDir = Split-Path -Parent $target
            if (-not (Test-Path -LiteralPath $targetDir)) {
                New-Item -ItemType Directory -Path $targetDir -Force | Out-Null
            }
            Copy-Item -LiteralPath $file.FullName -Destination $target -Force
        }
        Write-Host "Copied $($resourceFiles.Count) resource files"
    }

    # Fail the build instead of shipping a plugin that cannot find its host profile.
    $profileResources = @(Get-ChildItem -LiteralPath (Join-Path $classes 'host-profiles') -Filter '*.properties' -ErrorAction SilentlyContinue)
    if ($profileResources.Count -eq 0) { throw 'Packaged classes/host-profiles/*.properties is missing' }
    if (-not (Test-Path -LiteralPath (Join-Path $classes 'preference_config.json'))) {
        throw 'Packaged classes/preference_config.json is missing'
    }
}

$manifest = @(
    'Manifest-Version: 1.0',
    "Plugin-Class: $mainClass",
    "Plugin-Id: $pluginId",
    "Plugin-Version: $pluginVersion",
    'Plugin-Provider: GuoMr',
    "Plugin-Name: $pluginName",
    'Plugin-Open-Source-Url: https://github.com/guobaisanxiu/Salt-Asmr-One',
    'Plugin-Description: 在 SPW（Salt Player for Windows）中浏览与播放 ASMR.ONE 作品，支持登录、歌单、字幕歌词与离线下载。',
    'Plugin-Has-Config: true',
    'Plugin-Permissions: class-transform',
    ''
)
$utf8 = New-Object System.Text.UTF8Encoding($false)
$folded = New-Object System.Collections.Generic.List[string]
foreach ($line in $manifest) {
    $current = ''
    $currentBytes = 0
    $firstLine = $true
    foreach ($ch in $line.ToCharArray()) {
        $chBytes = $utf8.GetByteCount([string]$ch)
        $limit = 71
        if ($firstLine) { $limit = 70 }
        if (($currentBytes + $chBytes) -gt $limit) {
            $folded.Add($current)
            $current = ' ' + $ch
            $currentBytes = 1 + $chBytes
            $firstLine = $false
        } else {
            $current += $ch
            $currentBytes += $chBytes
        }
    }
    $folded.Add($current)
}
$metaDir = Join-Path $classes 'META-INF'
New-Item -ItemType Directory -Path $metaDir -Force | Out-Null
[System.IO.File]::WriteAllText((Join-Path $metaDir 'MANIFEST.MF'), ([string]::Join("`r`n", $folded) + "`r`n`r`n"), $utf8)

New-Item -ItemType Directory -Path $libDir -Force | Out-Null
$artifact = Join-Path $libDir "plugin-$pluginId-$pluginVersion.spmod"
$temporary = Join-Path $buildDir 'spmod.zip'
if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary -Force }
if (Test-Path -LiteralPath $artifact) { Remove-Item -LiteralPath $artifact -Force }

Add-Type -AssemblyName System.IO.Compression.FileSystem
Add-Type -AssemblyName System.IO.Compression
$zip = [System.IO.Compression.ZipFile]::Open($temporary, [System.IO.Compression.ZipArchiveMode]::Create)
try {
    foreach ($file in Get-ChildItem -LiteralPath $classes -File -Recurse) {
        $relative = $file.FullName.Substring($classes.Length + 1).Replace('\', '/')
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
            $zip, $file.FullName, 'classes/' + $relative,
            [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
    }
} finally {
    $zip.Dispose()
}
Move-Item -LiteralPath $temporary -Destination $artifact -Force

$sizeKb = [math]::Round((Get-Item -LiteralPath $artifact).Length / 1KB, 1)
Write-Host ''
Write-Host "Host : $salt"
Write-Host "JDK  : $jdk"
Write-Host "Artifact: $artifact ($sizeKb KB)"
Write-Host 'Import the .spmod via Workshop -> Mod management -> Import mod, then enable it.'


exit 0






