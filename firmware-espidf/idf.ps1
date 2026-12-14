# Keep this a simple forwarding script: advanced PowerShell parameter binding
# treats idf.py's -p as an ambiguous common parameter on PowerShell 7.
$IdfArguments = @($args)
if ($IdfArguments.Count -eq 0) { $IdfArguments = @('build') }

$ErrorActionPreference = 'Stop'
$env:PYTHONUTF8 = '1'
$activation = 'C:\Espressif\tools\Microsoft.v6.1.PowerShell_profile.ps1'
if (-not $env:IDF_PATH -or -not (Get-Command idf.py -ErrorAction SilentlyContinue)) {
    if (-not (Test-Path -LiteralPath $activation)) {
        throw 'Activate ESP-IDF 6.1 first, or update the activation path in idf.ps1.'
    }
    . $activation
}
Push-Location $PSScriptRoot
try {
    & idf.py @IdfArguments
    $result = $LASTEXITCODE
} finally {
    Pop-Location
}
exit $result
