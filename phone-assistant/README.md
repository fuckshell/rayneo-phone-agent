# Phone Assistant Android client

This directory contains the source for the optional Android companion used by
the phone-agent example. It provides microphone capture, a foreground relay,
an accessibility action surface, phone camera and gallery input, per-recording
transcript updates, task notifications, and rhythm/location/sleep sync.

The sample is intentionally local-only: the Java client talks to
`127.0.0.1:18880`, which works with `adb reverse`. If a deployment uses a
user-owned relay or tunnel, make that endpoint an explicit build-time change
and review it before installing the APK. No public server, device serial,
signing key, APK, or runtime log is included here.

## Build

Install an Android SDK with build-tools 36.0.0 and platform 34, and a recent
JDK that supports Java 8 source compatibility. Set `ANDROID_SDK_ROOT` (or `ANDROID_HOME`) and
`JAVA_HOME`, then run:

```powershell
./build.ps1
```

The script produces an unsigned, aligned `build/phone-ai-aligned.apk`.
Sign locally before installation. Never commit an APK or a keystore.

Vector icons are covered by [the Lucide license](assets/LICENSE-lucide.txt).
The welcome screen uses a microphone icon when no custom artwork is supplied.
Private pet frames, native translation binaries, pairing files and hosted
image/video services are omitted. These features require separately supplied
assets or services. The public client never enables accessibility automatically;
on an authorized device, use Android Settings to enable it when needed.

## Tests

```powershell
./test-rhythm.ps1
```

The Python tests inspect the Android contract and the JVM test covers the
deterministic rhythm policy. Device, root, Health Connect, and location
features require explicit permission on the target phone.

To run the seven host-side voice, pet and translation checks with a JDK (PowerShell,
from this directory):

```powershell
$classes = Join-Path ([System.IO.Path]::GetTempPath()) ([Guid]::NewGuid().ToString())
New-Item -ItemType Directory -Path $classes | Out-Null
$names = 'PetMotion','PetDrag','PetGeometry','PetAnimationPolicy','PageTranslationResult','TranslationCache','VoiceTurns'
$sources = foreach ($n in $names) { "src/com/zeyu/phoneai/assistant/$n.java"; "tests/${n}Test.java" }
javac -encoding UTF-8 -d $classes $sources
if ($LASTEXITCODE) { throw 'Compilation failed' }
foreach ($n in $names) {
    $class = if ($n -in 'PageTranslationResult','TranslationCache','VoiceTurns') { "com.zeyu.phoneai.assistant.${n}Test" } else { "${n}Test" }
    java -cp $classes $class
    if ($LASTEXITCODE) { throw "$class failed" }
}
```
