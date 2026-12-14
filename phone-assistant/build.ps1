$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$sdk = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } elseif ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { throw 'Set ANDROID_SDK_ROOT or ANDROID_HOME before building.' }
$javaHome = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { throw 'Set JAVA_HOME before building.' }
$candidates = @('R', 'S', 'T', 'U', 'V', 'W', 'X', 'Y', 'Z')
$workDrive = $candidates | Where-Object { -not (Get-PSDrive -Name $_ -ErrorAction SilentlyContinue) } | Select-Object -First 1
if (-not $workDrive) { throw 'No free drive letter is available for the temporary build mapping.' }
$drive = "${workDrive}:"
& subst $drive $root
if ($LASTEXITCODE -ne 0) { throw 'Could not create a temporary ASCII-path mapping for the project.' }

try {
    $workRoot = "$drive\"
    $out = Join-Path $workRoot 'build'
    New-Item -ItemType Directory -Force $out, (Join-Path $out 'compiled'), (Join-Path $out 'dex') | Out-Null

    $resInput = Join-Path $out 'res-input'
    $generated = Join-Path $out 'generated'
    $safeOut = [IO.Path]::GetFullPath($out) + '\'
    foreach ($target in @($resInput, $generated, (Join-Path $out 'classes'), (Join-Path $out 'apk'), (Join-Path $out 'dex'))) {
        if (-not [IO.Path]::GetFullPath($target).StartsWith($safeOut, [StringComparison]::OrdinalIgnoreCase)) {
            throw 'Cleanup target must be inside build/'
        }
        if (Test-Path -LiteralPath $target) { Remove-Item -LiteralPath $target -Recurse -Force }
    }
    New-Item -ItemType Directory -Force $generated, (Join-Path $out 'dex') | Out-Null
    New-Item -ItemType Directory -Force $resInput | Out-Null
    # aapt2 cannot traverse this OneDrive reparse-point path directly.
    Copy-Item (Join-Path $workRoot 'res\*') $resInput -Recurse -Force
    & "$sdk\build-tools\36.0.0\aapt2.exe" compile --dir $resInput -o (Join-Path $out 'res.zip')
    if ($LASTEXITCODE -ne 0) { throw 'aapt2 resource compilation failed.' }

    & "$sdk\build-tools\36.0.0\aapt2.exe" link -I "$sdk\platforms\android-34\android.jar" --manifest (Join-Path $workRoot 'AndroidManifest.xml') -R (Join-Path $out 'res.zip') -o (Join-Path $out 'phone-ai-unsigned.apk') --auto-add-overlay --min-sdk-version 24 --target-sdk-version 35 --java $generated
    if ($LASTEXITCODE -ne 0) { throw 'aapt2 manifest linking failed.' }

    $sources = Get-ChildItem -Path (Join-Path $workRoot 'src'), $generated -Recurse -Filter *.java | ForEach-Object FullName
    & (Join-Path $javaHome 'bin\javac.exe') -encoding UTF-8 -source 8 -target 8 -classpath "$sdk\platforms\android-34\android.jar" -d (Join-Path $out 'classes') $sources
    if ($LASTEXITCODE -ne 0) { throw 'javac compilation failed.' }

    $classFiles = Get-ChildItem (Join-Path $out 'classes') -Recurse -Filter *.class | ForEach-Object FullName
    & "$sdk\build-tools\36.0.0\d8.bat" --lib "$sdk\platforms\android-34\android.jar" --output (Join-Path $out 'dex') $classFiles
    if ($LASTEXITCODE -ne 0) { throw 'D8 dex compilation failed.' }
    Copy-Item (Join-Path $out 'dex\classes.dex') (Join-Path $out 'compiled\classes.dex') -Force

    $tmp = Join-Path $out 'apk'
    $zipInput = Join-Path $out 'phone-ai-input.zip'
    Copy-Item (Join-Path $out 'phone-ai-unsigned.apk') $zipInput -Force
    Expand-Archive -Path $zipInput -DestinationPath $tmp -Force
    Copy-Item (Join-Path $out 'compiled\classes.dex') (Join-Path $tmp 'classes.dex') -Force
    Copy-Item (Join-Path $workRoot 'assets') (Join-Path $tmp 'assets') -Recurse -Force
    Remove-Item (Join-Path $out 'phone-ai-unsigned.apk') -Force
    & (Join-Path $javaHome 'bin\jar.exe') c0f (Join-Path $out 'phone-ai-unsigned.apk') -C $tmp .
    if ($LASTEXITCODE -ne 0) { throw 'APK assembly failed.' }

    $alignedApk = Join-Path $out 'phone-ai-aligned.apk'
    & "$sdk\build-tools\36.0.0\zipalign.exe" -f -p 4 (Join-Path $out 'phone-ai-unsigned.apk') $alignedApk
    if ($LASTEXITCODE -ne 0) { throw 'APK alignment failed.' }
    Write-Host (Join-Path $root 'build\phone-ai-aligned.apk')
}
finally {
    & subst $drive /d
}
