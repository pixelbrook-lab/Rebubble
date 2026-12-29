$ErrorActionPreference = 'Stop'

$Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$BuildDir = Join-Path $Root 'build'
$OutDir = Join-Path $Root 'dist'

$JavaHome = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { throw 'Please set JAVA_HOME (JDK 11+).' }
$AndroidHome = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else { throw 'Please set ANDROID_HOME or ANDROID_SDK_ROOT.' }
$BuildToolsVer = if ($env:ANDROID_BUILD_TOOLS) { $env:ANDROID_BUILD_TOOLS } else {
    (Get-ChildItem (Join-Path $AndroidHome 'build-tools') -Directory | Sort-Object Name -Descending | Select-Object -First 1).Name
}
$PlatformVer = if ($env:ANDROID_PLATFORM) { $env:ANDROID_PLATFORM } elseif (Test-Path (Join-Path $AndroidHome 'platforms\android-36')) { 'android-36' } else {
    (Get-ChildItem (Join-Path $AndroidHome 'platforms') -Directory | Sort-Object Name -Descending | Select-Object -First 1).Name
}
$JdkBin = Join-Path $JavaHome 'bin'
$BuildTools = Join-Path (Join-Path $AndroidHome 'build-tools') $BuildToolsVer
$AndroidJar = Join-Path (Join-Path (Join-Path $AndroidHome 'platforms') $PlatformVer) 'android.jar'
$XposedApiJar = if ($env:LIBXPOSED_API_JAR) { $env:LIBXPOSED_API_JAR } else { throw 'Please set LIBXPOSED_API_JAR to libxposed api-101/102 jar path.' }

if (Test-Path $BuildDir) { Remove-Item -Recurse -Force $BuildDir }
New-Item -ItemType Directory -Force -Path "$BuildDir\stubs", "$BuildDir\classes", "$BuildDir\dex", "$BuildDir\res_flat", $OutDir | Out-Null

Write-Host "[1/6] Compiling compileOnly legacy Xposed stubs..."
$stubSources = @(Get-ChildItem "$Root\src\compileOnly\java" -Recurse -Filter '*.java' | Select-Object -ExpandProperty FullName)
& "$JdkBin\javac.exe" -encoding UTF-8 --release 11 -d "$BuildDir\stubs" @stubSources
if ($LASTEXITCODE -ne 0) { throw 'stub javac failed' }

Write-Host "[2/6] Compiling module Java sources..."
$mainSources = @(Get-ChildItem "$Root\src\main\java" -Recurse -Filter '*.java' | Select-Object -ExpandProperty FullName)
& "$JdkBin\javac.exe" -encoding UTF-8 --release 11 `
    -cp "$AndroidJar;$XposedApiJar;$BuildDir\stubs" `
    -d "$BuildDir\classes" `
    @mainSources
if ($LASTEXITCODE -ne 0) { throw 'main javac failed' }

Write-Host "[3/6] Running d8..."
$classFiles = @(Get-ChildItem "$BuildDir\classes" -Recurse -Filter '*.class' | Select-Object -ExpandProperty FullName)
& "$BuildTools\d8.bat" --release --min-api 33 `
    --lib $AndroidJar `
    --classpath $XposedApiJar `
    --classpath "$BuildDir\stubs" `
    --output "$BuildDir\dex" `
    @classFiles
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

Write-Host "[4/6] Compiling resources & linking base APK with aapt2..."
& "$BuildTools\aapt2.exe" compile --dir "$Root\src\main\res" -o "$BuildDir\res_flat\res.zip"
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile failed' }

$UnsignedApk = "$BuildDir\unsigned.apk"
& "$BuildTools\aapt2.exe" link `
    -o $UnsignedApk `
    -I $AndroidJar `
    --manifest "$Root\src\main\AndroidManifest.xml" `
    --min-sdk-version 33 `
    --target-sdk-version 36 `
    "$BuildDir\res_flat\res.zip"
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

Write-Host "[5/6] Packaging classes.dex, META-INF/xposed/* & assets/xposed_init..."
python -X utf8 -c @"
import zipfile, os
apk = r'$UnsignedApk'
root = r'$Root'
dex = r'$BuildDir\dex\classes.dex'
with zipfile.ZipFile(apk, 'a', compression=zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
    for fn in ['module.prop', 'java_init.list', 'scope.list']:
        z.write(os.path.join(root, 'src', 'main', 'resources', 'META-INF', 'xposed', fn), f'META-INF/xposed/{fn}')
    z.write(os.path.join(root, 'src', 'main', 'assets', 'xposed_init'), 'assets/xposed_init')
"@
if ($LASTEXITCODE -ne 0) { throw 'zip packaging failed' }

$AlignedApk = "$BuildDir\aligned.apk"
& "$BuildTools\zipalign.exe" -f -p 4 $UnsignedApk $AlignedApk
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }

Write-Host "[6/6] Signing APK..."
$Keystore = $env:KEYSTORE_PATH
$KeyAlias = if ($env:KEY_ALIAS) { $env:KEY_ALIAS } else { 'rebubble' }
$StorePass = $env:KEYSTORE_PASS
$KeyPass = if ($env:KEY_PASS) { $env:KEY_PASS } else { $StorePass }

if (-not $Keystore) {
    $Keystore = "$BuildDir\debug.p12"
    $KeyAlias = 'androiddebugkey'
    $StorePass = 'android'
    $KeyPass = 'android'
    & "$JdkBin\keytool.exe" -genkeypair -noprompt `
        -keystore $Keystore -storetype PKCS12 `
        -alias $KeyAlias -keyalg RSA -keysize 2048 -validity 3650 `
        -storepass $StorePass -keypass $KeyPass `
        -dname 'CN=Android Debug, O=Android, C=US'
    if ($LASTEXITCODE -ne 0) { throw 'debug keytool failed' }
}

$ApkName = if ($env:APK_NAME) { $env:APK_NAME } else { 'Rebubble-v1.0.0.apk' }
$FinalApk = Join-Path $OutDir $ApkName
& "$BuildTools\apksigner.bat" sign `
    --v2-signing-enabled true `
    --v3-signing-enabled true `
    --ks $Keystore `
    --ks-key-alias $KeyAlias `
    --ks-pass "pass:$StorePass" `
    --key-pass "pass:$KeyPass" `
    --out $FinalApk `
    $AlignedApk
if ($LASTEXITCODE -ne 0) { throw 'apksigner failed' }

Remove-Item -Force -ErrorAction SilentlyContinue "$FinalApk.idsig"
& "$BuildTools\apksigner.bat" verify --verbose $FinalApk
if ($LASTEXITCODE -ne 0) { throw 'apksigner verify failed' }

Get-Item $FinalApk | Select-Object FullName, Length
