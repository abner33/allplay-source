param(
    [switch]$Regression,
    [switch]$Release,
    [switch]$AllowTestKey,
    [string]$PackageId,
    [string]$SigningProperties = $env:ALLPLAY_SIGNING_PROPERTIES
)
if ($Release -and $SigningProperties) {
    $env:ALLPLAY_SIGNING_PROPERTIES = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($SigningProperties)
}
$ErrorActionPreference = "Stop"
Set-Location -LiteralPath $PSScriptRoot

function Fail($msg) {
    Write-Host "ERROR: $msg" -ForegroundColor Red
    exit 1
}

function Assert-Exit($step) {
    if ($LASTEXITCODE -ne 0) {
        Fail "$step failed (exit $LASTEXITCODE)"
    }
}

if ($Release -and $Regression) { Fail "Choose either -Release or -Regression" }
if ($Release -and !$PackageId) { Fail "-Release requires -PackageId" }
if (!$Release -and $PackageId) { Fail "-PackageId requires -Release" }
if (!$Release -and $AllowTestKey) { Fail "-AllowTestKey requires -Release" }
if ($Release) {
    $keyArgs = @()
    if ($AllowTestKey) { $keyArgs += '--allow-test-key' }
    & python release.py check $PackageId @keyArgs
    Assert-Exit "Release configuration"
}
[xml]$version = Get-Content -Raw -Encoding UTF8 AndroidManifest.xml
$expected = ([int]$version.manifest.versionCode / 100.0).ToString("F2",[Globalization.CultureInfo]::InvariantCulture)
if ($version.manifest.versionName -cne $expected) { Fail "versionName must equal versionCode / 100 ($expected)" }

# SDK 경로 설정
$BT = "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0"
$PLATFORM_JAR = "$env:LOCALAPPDATA\Android\Sdk\platforms\android-36\android.jar"
$D8 = Join-Path $BT "d8.bat"
$AAPT = Join-Path $BT "aapt.exe"
$ZIPALIGN = Join-Path $BT "zipalign.exe"
$APKSIGNER = Join-Path $BT "apksigner.bat"

# 사전조건 검사
if (-not (Test-Path $BT)) { Fail "Build tools not found at $BT" }
if (-not (Test-Path $PLATFORM_JAR)) { Fail "Platform jar not found at $PLATFORM_JAR" }
$native = (Resolve-Path "libs\aar\jni\arm64-v8a").Path
if ((Get-FileHash -LiteralPath "$native\libavfilter.so" -Algorithm SHA256).Hash -ne "7a7ff54b43da83fb36852b92b97a8eb435669d1e8a299a82adf806f07348db14") {
    throw "Wrong libavfilter.so. See engine/apfast/REPRODUCE.md"
}
$clang = "$env:LOCALAPPDATA\Android\Sdk\ndk\27.0.12077973\toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe"
if (-not (Test-Path -LiteralPath $clang)) { Fail "Missing NDK clang at $clang" }

# Direct NDK clang driver, no cargo-ndk. Keep the checked-in dependency versions.
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = $clang
$features = if ($Regression) { @('--features','regression') } else { @() }
# Apply to target dependencies as well as the final crate, including paths with spaces.
$savedFlags = $env:CARGO_ENCODED_RUSTFLAGS
try {
    $flags = if ($savedFlags) { $savedFlags -split [char]31 } elseif ($env:RUSTFLAGS) { $env:RUSTFLAGS -split '\s+' }
    $roots = @($env:USERPROFILE, $env:CARGO_HOME, (Split-Path $PSScriptRoot)) | Where-Object { $_ }
    $remap = foreach ($root in $roots) {
        "--remap-path-prefix=$root=/build"
        "--remap-path-prefix=$($root.Replace('\','/'))=/build"
    }
    $env:CARGO_ENCODED_RUSTFLAGS = (@($flags) + $remap | Where-Object { $_ }) -join [char]31
    & cargo rustc @features --manifest-path ..\core\Cargo.toml --locked --release --target aarch64-linux-android --lib -- -L "native=$native" -C link-arg=--target=aarch64-linux-android26 -C "link-arg=-Wl,-z,max-page-size=16384"
} finally {
    $env:CARGO_ENCODED_RUSTFLAGS = $savedFlags
}
Assert-Exit "allplay-core"

# Keep the other variants available for package comparisons.
if (Test-Path "out/work") {
    Remove-Item -Recurse -Force "out/work"
}
New-Item -ItemType Directory -Path "out/work/classes" | Out-Null
New-Item -ItemType Directory -Path "out/work/gen" | Out-Null
New-Item -ItemType Directory -Path "out/work/dex" | Out-Null
New-Item -ItemType Directory -Path "out/work/apklib\lib\arm64-v8a" | Out-Null

# Generate simple globs for pre-31 Android and unbounded suffixes on newer devices.
$rules = Get-Content -Raw -Encoding UTF8 "src/dev/abner/allplay/LibraryRules.java"
$paths = foreach ($kind in @('VIDEO','MUSIC','PLAYLIST')) {
    $line = [regex]::Match($rules, ('String ' + $kind + ' = "([a-z0-9 ]+)";'))
    if (!$line.Success) { Fail "LibraryRules.$kind" }
    foreach ($ext in $line.Groups[1].Value.Split(' ')) {
        foreach ($suffix in @($ext,$ext.ToUpperInvariant())) {
            '                <data android:pathSuffix=".' + $suffix + '" />'
            foreach ($dots in 1..6) {
                '                <data android:pathPattern="' + ('.*\\.' * $dots) + $suffix + '" />'
            }
        }
    }
}
$xml = Get-Content -Raw -Encoding UTF8 "AndroidManifest.xml"
$marker = '                <!-- GENERATED_MEDIA_PATHS -->'
if (!$xml.Contains($marker)) { Fail 'Missing media path marker' }
$xml = $xml.Replace($marker, ($paths -join [Environment]::NewLine))
$rename = @()
if ($Regression) {
    # aapt supports both rename switches. Keep R.java and all JNI classes in the Java namespace.
    $testPackage = 'dev.abner.allplay.test'
    $rename = @('--rename-manifest-package',$testPackage,'--rename-instrumentation-target-package',$testPackage)
    $xml = $xml.Replace('android:label="allplay"', 'android:label="allplay &#xC2DC;&#xD5D8;"')
    $testProvider = '<provider android:name="dev.abner.allplay.Regression$Slow" android:authorities="' + $testPackage + '.slow" android:exported="false"/>'
    $testProvider += '<provider android:name="dev.abner.allplay.Regression$Proxy" android:authorities="' + $testPackage + '.proxy" android:process=":slow" android:exported="false"/></application>'
    $runner = '<instrumentation android:name="dev.abner.allplay.Regression" android:targetPackage="' + $testPackage + '"/></manifest>'
    $xml = $xml.Replace('</application>', $testProvider).Replace('</manifest>', $runner)
}
$manifest = "out/work/AndroidManifest.xml"
[IO.File]::WriteAllText((Join-Path $PSScriptRoot $manifest), $xml)

# 0.5 aapt -J : R.java 생성
Write-Host "Step 0.5: Generating R.java..." -ForegroundColor Cyan
if ($Release) {
    $aapt2 = Join-Path $BT "aapt2.exe"
    & $aapt2 compile --dir res -o out/work/resources.zip
    Assert-Exit "aapt2 compile"
    & $aapt2 link --proto-format --manifest $manifest --rename-manifest-package $PackageId -I $PLATFORM_JAR -A assets --java out/work/gen -o out/work/base.apk out/work/resources.zip
    Assert-Exit "aapt2 link"
} else {
    & $AAPT package -f -m -M $manifest -S res -I $PLATFORM_JAR -J "out/work/gen"
    Assert-Exit "aapt -J (R.java)"
}
if (-not (Test-Path "out/work/gen\dev\abner\allplay\R.java")) { Fail "R.java was not generated" }

# 1. 앱 소스 + R.java 컴파일
Write-Host "Step 1b: Compiling app sources..." -ForegroundColor Cyan
$javaFiles = @(Get-ChildItem -Path "src" -Filter "*.java" -Recurse | ForEach-Object { $_.FullName })
$javaFiles += "out/work/gen\dev\abner\allplay\R.java"
if ($Release) {
    # Strip application diagnostics from the release sources before javac.
    $javaFiles = foreach ($sourceFile in $javaFiles) {
        $code = [IO.File]::ReadAllText((Resolve-Path $sourceFile))
        if ($code -match 'Log\.[ew]\(') {
            $copyPath = Join-Path "$PSScriptRoot/out/work" (Split-Path $sourceFile -Leaf)
            [IO.File]::WriteAllText($copyPath, ($code -replace '(?:android\.util\.)?Log\.[ew]\(', 'if (false) $0'))
            $copyPath
        } else { $sourceFile }
    }
}
if ($Regression) {
    # Simulate a stale VO acknowledgement only in the instrumented copy.
    $source = $javaFiles | Where-Object { $_ -like '*\NativeCore.java' }
    $probe = 'String vo = getPropertyString("current-vo");'
    $copy = [IO.File]::ReadAllText($source).Replace($probe, 'String vo = Regression.observeVo(getPropertyString("current-vo"));')
    $copy = $copy.Replace('static final boolean DIAGNOSTICS = false;', 'static final boolean DIAGNOSTICS = true;')
    $copy = $copy.Replace('controller.onSnapshot(s);', 'Regression.tracePosition(s); controller.onSnapshot(s);')
    [IO.File]::WriteAllText((Join-Path $PSScriptRoot "out/work/NativeCore.java"), $copy)
    $javaFiles = @($javaFiles | Where-Object { $_ -ne $source }) + @("out/work/NativeCore.java", "tests/Regression.java")
    $source = $javaFiles | Where-Object { $_ -like '*\PlaybackService.java' }
    $copy = [IO.File]::ReadAllText($source)
    foreach ($action in 'onPlay','onPause','onSkipToNext','onSkipToPrevious') {
        $copy = $copy.Replace("void $action() {",('void '+$action+'() { Log.i("allplay.resume","'+$action+'");'))
    }
    $copy = $copy.Replace('void onSeekTo(long pos) {','void onSeekTo(long pos) { Log.i("allplay.resume","seekTo="+pos);')
    $copy = $copy.Replace('controller.togglePause();','{ Log.i("allplay.resume","toggle"); controller.togglePause(); }')
    $copy = $copy.Replace('session.setPlaybackState(published);','Log.i("allplay.resume","publish="+positionMs+" state="+pbState); session.setPlaybackState(published);')
    $copy = $copy.Replace('String artSig=', 'Regression.traceSession(controller,published); String artSig=')
    [IO.File]::WriteAllText((Join-Path $PSScriptRoot "out/work/PlaybackService.java"), $copy)
    $javaFiles = @($javaFiles | Where-Object { $_ -ne $source }) + "out/work/PlaybackService.java"
}
& javac -encoding utf-8 -nowarn --release 8 -cp $PLATFORM_JAR -d "out/work/classes" $javaFiles
Assert-Exit "javac (src)"

# 2. d8 - Class 파일을 Dex로 변환
Write-Host "Step 2: Converting class files to Dex..." -ForegroundColor Cyan
$classFiles = Get-ChildItem -Path "out/work/classes" -Filter "*.class" -Recurse | Resolve-Path -Relative

& $D8 --release --min-api 26 --lib $PLATFORM_JAR --output "out/work/dex" $classFiles
Assert-Exit "d8"

if ($Release) {
    & python release.py bundle $PackageId @keyArgs
    Assert-Exit "Play bundle"
    return
}

# 3. aapt package - 리소스와 자산 패키징
Write-Host "Step 3: Packaging resources with aapt..." -ForegroundColor Cyan
& $AAPT package -f -M $manifest -S res -A assets -I $PLATFORM_JAR -F "out/work/app.unsigned.apk" @rename
Assert-Exit "aapt package"

# 4. classes.dex 추가 (멀티덱스 가능성 고려)
Write-Host "Step 4: Adding classes.dex to APK..." -ForegroundColor Cyan
Push-Location "out/work/dex"
try {
    $dexFiles = Get-ChildItem -Filter "classes*.dex"
    if ($dexFiles.Count -eq 0 -or $dexFiles -eq $null) {
        Fail "No classes.dex found in out\dex"
    }
    foreach ($dex in $dexFiles) {
        & $AAPT add "..\app.unsigned.apk" $dex.Name
        Assert-Exit "aapt add $dex"
    }
} finally {
    Pop-Location
}

# 5. 네이티브 라이브러리 추가
Write-Host "Step 5: Copying and adding native libraries (*.so)..." -ForegroundColor Cyan
Copy-Item -LiteralPath "..\core\target\aarch64-linux-android\release\liballplay_core.so" -Destination "out/work/apklib\lib\arm64-v8a"
Copy-Item -Path "libs\aar\jni\arm64-v8a\*.so" -Exclude "libplayer.so" -Destination "out/work/apklib\lib\arm64-v8a"

Push-Location "out/work/apklib"
try {
    $apkAbsPath = (Resolve-Path "..\app.unsigned.apk").Path
    $soFiles = Get-ChildItem -Filter "*.so" -Recurse -File
    foreach ($so in $soFiles) {
        # 상대 경로 생성 (반드시 슬래시(/) 사용)
        $relPath = "lib/arm64-v8a/$($so.Name)"
        & $AAPT add $apkAbsPath $relPath
        Assert-Exit "aapt add $relPath"
    }
} finally {
    Pop-Location
}

# Compressed .so files use extractNativeLibs=true. ELF LOAD alignment is 16 KiB.
Write-Host "Step 6: Aligning APK with zipalign..." -ForegroundColor Cyan
& $ZIPALIGN -f -P 16 4 "out/work/app.unsigned.apk" "out/work/app.aligned.apk"
Assert-Exit "zipalign"

# 7. apksigner
Write-Host "Step 7: Signing APK with apksigner..." -ForegroundColor Cyan
if (-not (Test-Path "debug.keystore")) {
    Write-Host "Generating debug.keystore..." -ForegroundColor Yellow
    & keytool -genkeypair -keystore debug.keystore -storepass android -keypass android -alias androiddebugkey -dname "CN=Android Debug" -keyalg RSA -validity 10000
    Assert-Exit "keytool"
}

& $APKSIGNER sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey --out "out/work/allplay_temp.apk" "out/work/app.aligned.apk"
Assert-Exit "apksigner sign"

# 최종 산출물 복사
$timestamp = Get-Date -Format "MMdd_HHmm"
$finalApkName = if ($Regression) { "out/regression.apk" } else { "out/allplay_$timestamp.apk" }
Copy-Item -Path "out/work/allplay_temp.apk" -Destination $finalApkName

# 성공 시 크기 출력
if (Test-Path $finalApkName) {
    $size = (Get-Item $finalApkName).Length
    Write-Host "Build Successful: $finalApkName ($size bytes)" -ForegroundColor Green
} else {
    Fail "Final APK could not be created!"
}
