$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $root

$jdk = if ($env:JAVA_HOME) { $env:JAVA_HOME } elseif (Test-Path "$env:LOCALAPPDATA\Programs\jdk-21") { "$env:LOCALAPPDATA\Programs\jdk-21" } else { "" }
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif (Test-Path "$env:LOCALAPPDATA\Android\Sdk") { "$env:LOCALAPPDATA\Android\Sdk" } else { "" }

if (-not $jdk -or -not (Test-Path "$jdk\bin\javac.exe")) { throw "JDK 21 tidak ditemukan. Pastikan JAVA_HOME terpasang." }
if (-not $sdk -or -not (Test-Path "$sdk\platforms\android-35\android.jar")) { throw "Android SDK platform android-35 tidak ditemukan di $sdk." }

$bt  = "$sdk\build-tools\35.0.0"
$jar = "$sdk\platforms\android-35\android.jar"
$javac = "$jdk\bin\javac.exe"
$keytool = "$jdk\bin\keytool.exe"
$env:JAVA_HOME = $jdk
$env:PATH = "$jdk\bin;$env:PATH"

New-Item -ItemType Directory -Force "$root\build\gen","$root\build\classes","$root\build\dex","$root\dist" | Out-Null

Write-Host "[1/5] Compiling resources (aapt2)..."
& "$bt\aapt2.exe" compile --dir "$root\res" -o "$root\build\res.zip"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& "$bt\aapt2.exe" link -I $jar --manifest "$root\AndroidManifest.xml" --java "$root\build\gen" -o "$root\build\unsigned.apk" "$root\build\res.zip" --auto-add-overlay
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "[2/5] Compiling Java sources (javac)..."
$javaFiles = Get-ChildItem -Recurse "$root\src","$root\build\gen" -Filter "*.java" | Select-Object -ExpandProperty FullName
& $javac --release 11 -classpath $jar -d "$root\build\classes" $javaFiles
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "[3/5] Converting bytecode to DEX (d8)..."
$classFiles = Get-ChildItem -Recurse "$root\build\classes" -Filter "*.class" | Select-Object -ExpandProperty FullName
& "$bt\d8.bat" --min-api 26 --lib $jar --output "$root\build\dex" $classFiles
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "[4/5] Packaging classes.dex & aligning APK..."
Add-Type -AssemblyName System.IO.Compression.FileSystem
$z = [System.IO.Compression.ZipFile]::Open("$root\build\unsigned.apk", "Update")
$existing = $z.GetEntry("classes.dex")
if ($existing) { $existing.Delete() }
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($z, "$root\build\dex\classes.dex", "classes.dex", "Optimal") | Out-Null
$z.Dispose()

& "$bt\zipalign.exe" -f -p 4 "$root\build\unsigned.apk" "$root\build\aligned.apk"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "[5/5] Signing HaydouMapsBridge.apk..."
$ks = "$root\build\haydou_debug.keystore"
if (-not (Test-Path $ks)) {
    & $keytool -genkeypair -keystore $ks -storepass haydou123 -alias haydou -keypass haydou123 -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=HaydouMaps,O=HaydouMaps,C=ID"
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

$outApk = "$root\dist\HaydouMapsBridge.apk"
& "$bt\apksigner.bat" sign --ks $ks --ks-pass pass:haydou123 --ks-key-alias haydou --key-pass pass:haydou123 --out $outApk "$root\build\aligned.apk"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$fi = Get-Item $outApk
Write-Host ("SUCCESS: " + $fi.FullName + " (" + [math]::Round($fi.Length / 1KB, 1) + " KB)")
