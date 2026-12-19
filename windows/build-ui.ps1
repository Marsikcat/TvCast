param(
    [string]$OutputDirectory = (Join-Path $PSScriptRoot '..\.build\emulator'),
    [switch]$Smoke
)
$ErrorActionPreference = 'Stop'
$framework = Join-Path $env:SystemRoot 'Microsoft.NET\Framework64\v4.0.30319'
$wpf = Join-Path $framework 'WPF'
$null = New-Item -ItemType Directory -Force -Path $OutputDirectory
# The GUI and its headless test always use the companion built from this checkout.
$savedCache = $env:GOCACHE
try {
    $env:GOCACHE = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\.build\go-cache'))
    & go.exe build -trimpath -ldflags '-s -w' -o "$OutputDirectory\TvCast-Windows.exe" `
        "$PSScriptRoot\main.go" "$PSScriptRoot\audio_windows.go" `
        "$PSScriptRoot\discover_windows.go" "$PSScriptRoot\process_audio_windows.go" "$PSScriptRoot\stream_windows.go"
    if ($LASTEXITCODE) { throw 'Windows sender build failed' }
} finally {
    $env:GOCACHE = $savedCache
}
function New-CastIcon {
    param([string]$Path)
    Add-Type -AssemblyName System.Drawing
    $image = [Drawing.Bitmap]::new(64, 64)
    $graphics = [Drawing.Graphics]::FromImage($image)
    $peach = [Drawing.SolidBrush]::new([Drawing.Color]::FromArgb(255, 170, 118))
    $stroke = [Drawing.Pen]::new($peach, 4)
    $png = [IO.MemoryStream]::new()
    try {
        $graphics.SmoothingMode = [Drawing.Drawing2D.SmoothingMode]::AntiAlias
        $graphics.Clear([Drawing.Color]::FromArgb(25, 25, 41))
        $stroke.StartCap = $stroke.EndCap = [Drawing.Drawing2D.LineCap]::Round
        $stroke.LineJoin = [Drawing.Drawing2D.LineJoin]::Round
        $graphics.DrawLines($stroke, [Drawing.Point[]]@('10,29','10,14','54,14','54,48','33,48'))
        $graphics.DrawArc($stroke, -5, 33, 30, 30, -90, 90)
        $graphics.DrawArc($stroke, 3, 41, 14, 14, -90, 90)
        $graphics.FillPolygon($peach, [Drawing.Point[]]@('28,23','41,31','28,39'))
        $image.Save($png, [Drawing.Imaging.ImageFormat]::Png)
        $writer = [IO.BinaryWriter]::new([IO.File]::Create($Path))
        try {
            # ICO directory and a single PNG frame.
            $writer.Write([byte[]]@(0,0,1,0,1,0,64,64,0,0,1,0,32,0))
            $writer.Write([int]$png.Length)
            $writer.Write([int]22)
            $writer.Write($png.ToArray())
        } finally { $writer.Dispose() }
    } finally {
        $png.Dispose()
        $stroke.Dispose()
        $peach.Dispose()
        $graphics.Dispose()
        $image.Dispose()
    }
}
New-CastIcon "$OutputDirectory\Cast.ico"
$options = @('/nologo', '/target:winexe', '/optimize+', '/codepage:65001', "/win32icon:$OutputDirectory\Cast.ico",
    "/r:$framework\System.Xaml.dll", "/r:$wpf\WindowsBase.dll",
    "/r:$wpf\PresentationCore.dll", "/r:$wpf\PresentationFramework.dll",
    "/resource:$PSScriptRoot\Desktop.xaml,CastUI.xaml")
$sources = @("$PSScriptRoot\Desktop.cs", "$PSScriptRoot\Landscape.cs")
& "$framework\csc.exe" @options "/out:$OutputDirectory\TvCast.exe" @sources
if ($LASTEXITCODE) { throw 'Windows UI build failed' }
if ($Smoke) {
    & "$framework\csc.exe" @options "/out:$OutputDirectory\DesktopSmoke.exe" '/main:DesktopSmoke' @sources "$PSScriptRoot\..\tests\DesktopSmoke.cs"
    if ($LASTEXITCODE) { throw 'Windows smoke build failed' }
}
