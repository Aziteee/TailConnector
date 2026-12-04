$ErrorActionPreference = 'Stop'

$RootDir = Split-Path -Parent $PSScriptRoot
$DaemonDir = Join-Path $RootDir 'daemon'
$BinPath = Join-Path $DaemonDir 'target\aarch64-linux-android\release\tailconnectord'
$DistDir = Join-Path $PSScriptRoot 'dist'
$ZipOut = Join-Path $DistDir 'tailconnectord-ksu.zip'
$AssetsOut = Join-Path $RootDir 'android\app\src\main\assets\tailconnectord-ksu.zip'

Push-Location $DaemonDir
try {
    cargo build --release --target aarch64-linux-android
    if ($LASTEXITCODE -ne 0) { throw "cargo cross-compile failed" }
} finally {
    Pop-Location
}

if (-not (Test-Path $BinPath)) {
    throw "Expected ARM64 binary not found at $BinPath"
}

New-Item -ItemType Directory -Force -Path $DistDir | Out-Null
New-Item -ItemType Directory -Force -Path (Split-Path -Parent $AssetsOut) | Out-Null

if (Test-Path $ZipOut) { Remove-Item -Force $ZipOut }

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$zip = [System.IO.Compression.ZipFile]::Open($ZipOut, [System.IO.Compression.ZipArchiveMode]::Create)
try {
    $textFiles = @('module.prop', 'service.sh', 'ctl.sh', 'action.sh', 'uninstall.sh')
    foreach ($name in $textFiles) {
        $src = Join-Path $PSScriptRoot $name
        $content = [System.IO.File]::ReadAllText($src, [System.Text.Encoding]::UTF8) -replace "`r`n", "`n"
        $bytes = [System.Text.Encoding]::UTF8.GetBytes($content)
        $entry = $zip.CreateEntry($name, [System.IO.Compression.CompressionLevel]::Optimal)
        $stream = $entry.Open()
        try {
            $stream.Write($bytes, 0, $bytes.Length)
        } finally {
            $stream.Dispose()
        }
    }

    $binBytes = [System.IO.File]::ReadAllBytes($BinPath)
    $binEntry = $zip.CreateEntry('bin/tailconnectord', [System.IO.Compression.CompressionLevel]::Optimal)
    $binStream = $binEntry.Open()
    try {
        $binStream.Write($binBytes, 0, $binBytes.Length)
    } finally {
        $binStream.Dispose()
    }
} finally {
    $zip.Dispose()
}

Copy-Item -Force $ZipOut $AssetsOut
Write-Output "Built KernelSU module zip:"
Write-Output "  $ZipOut ($((Get-Item $ZipOut).Length) bytes)"
Write-Output "  $AssetsOut ($((Get-Item $AssetsOut).Length) bytes)"
