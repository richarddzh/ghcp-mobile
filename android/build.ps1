param(
    $Platform = "$env:ANDROID_HOME\platforms\android-35\android.jar",
    $Tools = "$env:ANDROID_HOME\build-tools\35.0.0"
)
$ErrorActionPreference = 'Stop'
function Run($exe) {
    & $exe @args
    if ($LASTEXITCODE) { throw "$exe failed: $LASTEXITCODE" }
}
Push-Location $PSScriptRoot
try {
    $env:Path = "$env:JAVA_HOME\bin;$env:Path"
    $classes = "build\classes"
    if (Test-Path $classes) { Get-ChildItem $classes -Recurse -Filter '*.class' | Remove-Item }
    New-Item -ItemType Directory -Force $classes | Out-Null
    Run javac -encoding UTF-8 --release 8 -cp $Platform -d $classes src\MainActivity.java src\Relay.java src\Envelope.java
    Run jar cf build\app.jar -C $classes .
    Run "$Tools\d8.bat" --min-api 26 --lib $Platform --output build build\app.jar
    Run "$Tools\aapt.exe" package -f -M AndroidManifest.xml -I $Platform -F build\raw.apk
    Set-Location build
    Run "$Tools\aapt.exe" add raw.apk classes.dex
    Run "$Tools\zipalign.exe" -f 4 raw.apk aligned.apk
    if (!(Test-Path debug.keystore)) {
        Run keytool -genkeypair -keystore debug.keystore -alias debug -keyalg RSA -validity 3650 -storepass android -keypass android -dname 'CN=Android Debug'
    }
    Run "$Tools\apksigner.bat" sign --ks debug.keystore --ks-pass pass:android --out relay.apk aligned.apk
    Run "$Tools\apksigner.bat" verify relay.apk
    Write-Output (Resolve-Path relay.apk).Path
} finally { Pop-Location }
