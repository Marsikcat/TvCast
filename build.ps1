param(
    [string]$Sdk = $(if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } elseif ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { 'G:\Android' }),
    [string]$JavaHome = $env:JAVA_HOME,
    [switch]$EmulatorOnly
)

$ErrorActionPreference = 'Stop'
$platform = Join-Path $Sdk 'platforms\android-35\android.jar'
$tools = Join-Path $Sdk 'build-tools\34.0.0'
$work = Join-Path $PSScriptRoot '.build'
$scratch = Join-Path $work ([Guid]::NewGuid().ToString('N'))
$dist = Join-Path $PSScriptRoot 'dist'
if ($EmulatorOnly) { $dist = Join-Path $work 'emulator' }

function Invoke-Checked {
    param([string]$Tool, [string[]]$Arguments)
    & $Tool @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Tool failed with code $LASTEXITCODE" }
}

function Publish-File {
    param([string]$Source, [string]$Destination)
    if ([IO.File]::Exists($Destination)) {
        [IO.File]::Replace($Source, $Destination, [NullString]::Value)
    } else {
        [IO.File]::Move($Source, $Destination)
    }
}

if (!(Test-Path -LiteralPath $platform) -or !(Test-Path -LiteralPath "$tools\aapt2.exe")) {
    throw "Android 35 and Build Tools 34.0.0 are required in $Sdk"
}
if (!$JavaHome) {
    $keytool = Get-Command keytool.exe -ErrorAction SilentlyContinue
    if ($keytool) { $JavaHome = Split-Path -Parent (Split-Path -Parent $keytool.Source) }
}
if (!$JavaHome -or !(Test-Path -LiteralPath "$JavaHome\bin\javac.exe")) {
    throw 'Set JAVA_HOME or pass -JavaHome with a JDK path'
}
New-Item -ItemType Directory -Force -Path $scratch, $dist | Out-Null
$key = Join-Path $work 'cast-dev.p12'
$deps = Join-Path $work 'deps'
$zxing = Join-Path $deps 'zxing-core-3.5.4.jar'
$zxingLicense = Join-Path $deps 'zxing-LICENSE.txt'
$zxingHash = '71DE5D89341B5FCF5DD89DA7F44E84D825D0E084CDF3EC77C9ABE26B0F0CEB13'
$savedJava = $env:JAVA_HOME
$savedPassword = $env:TVCAST_STORE_PASS
$env:JAVA_HOME = $JavaHome
try {
    New-Item -ItemType Directory -Force -Path $deps | Out-Null
    if (!(Test-Path -LiteralPath $zxing)) {
        Invoke-Checked 'curl.exe' @('-fsSL', '--max-time', '60',
            'https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.4/core-3.5.4.jar',
            '-o', $zxing)
    }
    if ((Get-FileHash -LiteralPath $zxing -Algorithm SHA256).Hash -ne $zxingHash) {
        throw 'ZXing dependency checksum mismatch'
    }
    if (!(Test-Path -LiteralPath $zxingLicense)) {
        Invoke-Checked 'curl.exe' @('-fsSL', '--max-time', '60',
            'https://raw.githubusercontent.com/zxing/zxing/zxing-3.5.4/LICENSE', '-o', $zxingLicense)
    }
    $assets = Join-Path $scratch 'assets'
    New-Item -ItemType Directory -Force -Path "$assets\licenses" | Out-Null
    Copy-Item -LiteralPath $zxingLicense -Destination "$assets\licenses\zxing.txt"
    # Keep local credentials out of Git and out of Java command lines.
    if (!$env:TVCAST_STORE_PASS) {
        $protected = Join-Path $work 'cast-dev.pass'
        if (!(Test-Path -LiteralPath $protected)) {
            if (Test-Path -LiteralPath $key) {
                throw 'An existing signing key was found. Set TVCAST_STORE_PASS or restore cast-dev.pass.'
            }
            $bytes = New-Object byte[] 32
            $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
            try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
            [Convert]::ToBase64String($bytes) | ConvertTo-SecureString -AsPlainText -Force |
                ConvertFrom-SecureString | Set-Content -LiteralPath $protected -Encoding ascii
        }
        $secure = Get-Content -LiteralPath $protected | ConvertTo-SecureString
        $env:TVCAST_STORE_PASS = [Net.NetworkCredential]::new('', $secure).Password
    }
    if (!(Test-Path -LiteralPath $key)) {
        Invoke-Checked "$JavaHome\bin\keytool.exe" @(
            '-genkeypair', '-keystore', $key, '-storetype', 'PKCS12',
            '-storepass:env', 'TVCAST_STORE_PASS', '-keypass:env', 'TVCAST_STORE_PASS', '-alias', 'cast',
            '-keyalg', 'RSA', '-keysize', '2048', '-validity', '10000', '-dname', 'CN=TvCast'
        )
    }

    $resources = Join-Path $scratch 'res.zip'
    Invoke-Checked "$tools\aapt2.exe" @(
        'compile', '--dir', "$PSScriptRoot\common\res", '-o', $resources
    )
    foreach ($app in @(@{Folder = 'tv'; Name = 'TvCast-TV.apk'}, @{Folder = 'phone'; Name = 'TvCast-Android.apk'})) {
        $src = Join-Path $PSScriptRoot $app.Folder
        $obj = Join-Path $scratch $app.Folder
        $classes = Join-Path $obj 'classes'
        $dex = Join-Path $obj 'dex'
        New-Item -ItemType Directory -Force -Path $classes, $dex | Out-Null
        $base = Join-Path $obj 'base.apk'
        $aligned = Join-Path $obj 'aligned.apk'
        Invoke-Checked "$tools\aapt2.exe" @(
            'link', '-o', $base, '-I', $platform, '-A', $assets,
            '--manifest', "$src\AndroidManifest.xml",
            '--min-sdk-version', '26', '--target-sdk-version', '30', $resources
        )
        $java = @(Get-ChildItem "$PSScriptRoot\common\src", "$src\src" -Recurse -Filter *.java |
            ForEach-Object FullName)
        Invoke-Checked "$JavaHome\bin\javac.exe" (@('-encoding', 'UTF-8', '--release', '8', '-classpath',
            "$platform;$zxing", '-d', $classes) + $java)
        $compiled = @(Get-ChildItem -LiteralPath $classes -Recurse -Filter *.class |
            ForEach-Object FullName)
        $keep = Join-Path $obj 'keep.pro'
        @(
            '-keep class com.neon.tvcast.** extends android.app.Activity { *; }'
            '-keep class com.neon.tvcast.** extends android.app.Service { *; }'
            '-keepclassmembers enum com.google.zxing.** {'
            '    public static **[] values();'
            '    public static ** valueOf(java.lang.String);'
            '}'
        ) | Set-Content -LiteralPath $keep -Encoding ascii
        $r8 = Join-Path $tools 'lib\d8.jar'
        Invoke-Checked "$JavaHome\bin\java.exe" (@('-cp', $r8, 'com.android.tools.r8.R8',
            '--release', '--min-api', '26', '--lib', $platform, '--pg-conf', $keep,
            '--output', $dex, $zxing) + $compiled)
        Push-Location $dex
        try {
            Invoke-Checked "$tools\aapt.exe" @('add', $base, 'classes.dex')
        } finally {
            Pop-Location
        }
        Invoke-Checked "$tools\zipalign.exe" @('-f', '4', $base, $aligned)
        $apk = Join-Path $obj $app.Name
        Invoke-Checked "$tools\apksigner.bat" @(
            'sign', '--ks', $key, '--ks-key-alias', 'cast', '--ks-pass', 'env:TVCAST_STORE_PASS',
            '--v4-signing-enabled', 'false', '--out', $apk, $aligned
        )
        Invoke-Checked "$tools\apksigner.bat" @('verify', $apk)
        Publish-File $apk (Join-Path $dist $app.Name)
    }

    if ($EmulatorOnly) {
        Get-ChildItem -LiteralPath $dist | Select-Object Name, Length
        return
    }
    & "$PSScriptRoot\windows\build-ui.ps1" -OutputDirectory $scratch
    Publish-File "$scratch\TvCast-Windows.exe" "$dist\TvCast-Windows.exe"
    Publish-File "$scratch\TvCast.exe" "$dist\TvCast.exe"
    Get-ChildItem -LiteralPath $dist | Select-Object Name, Length
} finally {
    $env:JAVA_HOME = $savedJava
    $env:TVCAST_STORE_PASS = $savedPassword
    $resolvedScratch = (Resolve-Path -LiteralPath $scratch).Path
    $resolvedWork = (Resolve-Path -LiteralPath $work).Path
    if ((Split-Path -Parent $resolvedScratch) -eq $resolvedWork) {
        Remove-Item -LiteralPath $resolvedScratch -Recurse -Force
    }
}
