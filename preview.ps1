# Package the checked development builds only. This never updates dist or connects to a device.
$ErrorActionPreference = 'Stop'
$source = Join-Path $PSScriptRoot '.build\emulator'
$preview = Join-Path $PSScriptRoot 'preview'
$shots = Join-Path $preview 'screens'
$null = New-Item -ItemType Directory -Force -Path $preview,$shots
$files = @('TvCast.exe', 'TvCast-Windows.exe', 'TvCast-Android.apk', 'TvCast-TV.apk')
foreach ($name in $files) {
    $from = Join-Path $source $name
    $to = Join-Path $preview $name
    Copy-Item -LiteralPath $from -Destination $to -Force
    if ((Get-FileHash -LiteralPath $from).Hash -ne (Get-FileHash -LiteralPath $to).Hash) {
        throw "Preview copy mismatch for $name"
    }
}
foreach ($name in 'windows', 'windows-live', 'windows-code', 'phone', 'phone-live', 'phone-manual', 'tv') {
    Copy-Item -LiteralPath "$source\$name.png" -Destination $shots -Force
}
Copy-Item -LiteralPath "$PSScriptRoot\preview-info.txt" -Destination "$preview\README.txt" -Force
Compress-Archive -LiteralPath "$preview\TvCast.exe","$preview\TvCast-Windows.exe","$preview\README.txt" `
    -DestinationPath "$preview\TvCast-Windows.zip" -Force
Get-ChildItem -LiteralPath $preview -File | Select-Object Name, Length
