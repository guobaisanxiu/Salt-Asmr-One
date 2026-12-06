# Downloads and verifies the pinned Kotlin/Compose compiler toolchain (build tools only, never bundled).
# ASCII only.
param(
    [string]$ToolDirectory = ''
)
$ErrorActionPreference = 'Stop'
$root = Split-Path $PSScriptRoot -Parent
if (-not $ToolDirectory) { $ToolDirectory = Join-Path $root '.tools/kotlin-2.4.0' }
New-Item -ItemType Directory -Path $ToolDirectory -Force | Out-Null
$lockPath = Join-Path $PSScriptRoot 'kotlin-ui-toolchain.json'
$lock = Get-Content -LiteralPath $lockPath -Raw | ConvertFrom-Json
foreach ($item in $lock) {
    if ($item.file -notmatch '^[a-zA-Z0-9.\-]+\.jar$') { throw "Invalid toolchain file name: $($item.file)" }
    $target = Join-Path $ToolDirectory $item.file
    if (-not (Test-Path -LiteralPath $target)) {
        Write-Host "Downloading $($item.file)..."
        Invoke-WebRequest -Uri $item.url -OutFile $target -UseBasicParsing
    }
    $hash = (Get-FileHash -LiteralPath $target -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($hash -ne $item.sha256) { throw "Checksum mismatch: $($item.file)" }
}
Write-Host "Toolchain ready at $ToolDirectory"
