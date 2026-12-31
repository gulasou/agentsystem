param(
    [switch]$CheckOnly,
    [string]$DataDir,
    [int]$Port = 8075,
    [switch]$AllowLan
)
$ErrorActionPreference = 'Stop'
$python = Join-Path $PSScriptRoot '..\.venv\Scripts\python.exe'
if (!(Test-Path -LiteralPath $python)) {
    $python = if ($env:VIRTUAL_ENV) { Join-Path $env:VIRTUAL_ENV 'Scripts\python.exe' } else { 'python' }
}
$options = @('-B', (Join-Path $PSScriptRoot 'dev_start.py'), '--port', $Port)
if ($DataDir) { $options += @('--data-dir', $DataDir) }
if ($CheckOnly) { $options += '--check-only' }
if ($AllowLan) { $options += '--allow-lan' }
& $python @options
exit $LASTEXITCODE
