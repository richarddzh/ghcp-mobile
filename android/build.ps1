param(
    $Platform = "$env:ANDROID_HOME\platforms\android-35\android.jar",
    $Tools = "$env:ANDROID_HOME\build-tools\35.0.0",
    [string]$ReleaseKey,
    [int]$BuildNumber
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
    $zxing = 'build\core-3.5.3.jar'
    if (!(Test-Path $zxing)) {
        Invoke-WebRequest 'https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.3/core-3.5.3.jar' -OutFile $zxing
    }
    if ((Get-FileHash $zxing).Hash -ne '8D8064C1636FDAEF7189DD9055C7D59950A8940A12F2293956446EC3C109FD82') {
        throw 'ZXing checksum mismatch'
    }
    # Newer CommonMark versions use collection factories unavailable on API 26.
    $markdown = 'build\commonmark-0.21.0.jar'
    if (!(Test-Path $markdown)) {
        Invoke-WebRequest 'https://repo.maven.apache.org/maven2/org/commonmark/commonmark/0.21.0/commonmark-0.21.0.jar' -OutFile $markdown
    }
    if ((Get-FileHash $markdown).Hash -ne '81084A7035046FE306F0DBF16EF57A68D08EE5C97004EA867E62B5DB46E98AFB') {
        throw 'CommonMark checksum mismatch'
    }
    $tables = 'build\commonmark-ext-gfm-tables-0.21.0.jar'
    if (!(Test-Path $tables)) {
        Invoke-WebRequest 'https://repo.maven.apache.org/maven2/org/commonmark/commonmark-ext-gfm-tables/0.21.0/commonmark-ext-gfm-tables-0.21.0.jar' -OutFile $tables
    }
    if ((Get-FileHash $tables).Hash -ne 'FC05FE991F2254AB0C8F6CCB9F0B6EC1C2B6DF350389ED3E411AC6F52E7A75E5') {
        throw 'CommonMark tables checksum mismatch'
    }
    Run "$Tools\aapt.exe" package -f -m -J build -M AndroidManifest.xml -S res -I $Platform
    Run javac -encoding UTF-8 --release 8 -cp "$Platform;$zxing;$markdown;$tables" -d $classes build\dev\mobile\relay\R.java src\MainActivity.java src\Relay.java src\Envelope.java src\ScanActivity.java src\AzureLogin.java src\Markdown.java src\SessionTree.java src\LocalData.java
    $json = 'build\json-20240303.jar'
    if (!(Test-Path $json)) {
        Invoke-WebRequest 'https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar' -OutFile $json
    }
    if ((Get-FileHash $json).Hash -ne '3CF6CD6892E32E2B4C1C39E0F52F5248A2F5B37646FDFBB79A66B46B618414ED') {
        throw 'Test JSON library checksum mismatch'
    }
    $testPath = "$classes;$json;$markdown;$tables;$Platform"
    Run javac -encoding UTF-8 --release 8 -cp $testPath -d build\tests ..\tests\AzureLoginCheck.java
    Run java -ea -cp "build\tests;$testPath" dev.mobile.relay.AzureLoginCheck
    Run jar cf build\app.jar -C $classes .
    Run "$Tools\d8.bat" --min-api 26 --lib $Platform --output build build\app.jar $zxing $markdown $tables
    $manifest = 'AndroidManifest.xml'
    if ($ReleaseKey) {
        if ($BuildNumber -lt 1 -or !$env:ANDROID_STORE_PASSWORD) { throw 'Missing release number or signing password' }
        $ReleaseKey = (Resolve-Path $ReleaseKey).Path
        [xml]$xml = Get-Content $manifest -Raw
        $xml.manifest.versionCode = [string]($BuildNumber + 1)
        $xml.manifest.versionName = "0.1.$BuildNumber"
        $manifest = 'build\AndroidManifest.xml'
        $xml.Save((Join-Path $PSScriptRoot $manifest))
    }
    Run "$Tools\aapt.exe" package -f -M $manifest -S res -I $Platform -F build\raw.apk
    Set-Location build
    $entities = 'org/commonmark/internal/util/entities.properties'
    Run jar xf (Split-Path $markdown -Leaf) $entities META-INF/LICENSE.txt
    Run "$Tools\aapt.exe" add raw.apk classes.dex $entities META-INF/LICENSE.txt
    Run "$Tools\zipalign.exe" -f 4 raw.apk aligned.apk
    if ($ReleaseKey) {
        Run "$Tools\apksigner.bat" sign --ks $ReleaseKey --ks-type PKCS12 --ks-pass env:ANDROID_STORE_PASSWORD --out ghcp-mobile-relay.apk aligned.apk
    } else {
        if (!(Test-Path debug.keystore)) {
            Run keytool -genkeypair -keystore debug.keystore -alias debug -keyalg RSA -validity 3650 -storepass android -keypass android -dname 'CN=Android Debug'
        }
        Run "$Tools\apksigner.bat" sign --ks debug.keystore --ks-pass pass:android --out ghcp-mobile-relay.apk aligned.apk
    }
    Run "$Tools\apksigner.bat" verify --print-certs ghcp-mobile-relay.apk
    if ($ReleaseKey) {
        $package = & "$Tools\aapt.exe" dump badging ghcp-mobile-relay.apk
        if ($LASTEXITCODE -or !$package[0].Contains("versionCode='$($BuildNumber + 1)' versionName='0.1.$BuildNumber'")) {
            throw 'Unexpected APK version'
        }
    }
    Write-Output (Resolve-Path ghcp-mobile-relay.apk).Path
} finally { Pop-Location }
