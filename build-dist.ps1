$ErrorActionPreference = "Stop"

Write-Host "============================================"
Write-Host " Labeling-Vector Portable Distribution Build"
Write-Host "============================================"
Write-Host ""

$JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-17.0.15.6-hotspot"
$MVN = "C:\tools\apache-maven-3.9.6\bin\mvn.cmd"
$PROJECT = "C:\Users\frank\CascadeProjects\Labeling-vector"
$DIST = "$PROJECT\target\dist\Labeling-Vector"
$JLINK = "$JAVA_HOME\bin\jlink.exe"

# Step 1: Clean
Write-Host "[1/7] Cleaning old dist..."
if (Test-Path "$PROJECT\target\dist") { Remove-Item -Recurse -Force "$PROJECT\target\dist" }
Write-Host "Done.`n"

# Step 2: Maven build
Write-Host "[2/7] Building JAR and collecting dependencies..."
& $MVN -f "$PROJECT\pom.xml" package -DskipTests -q
if ($LASTEXITCODE -ne 0) { throw "Maven build failed!" }
Write-Host "Done.`n"

# Step 3: Assemble dist folder
Write-Host "[3/7] Assembling distribution folder..."
New-Item -ItemType Directory -Force -Path "$DIST\lib" | Out-Null
New-Item -ItemType Directory -Force -Path "$DIST\modules" | Out-Null
New-Item -ItemType Directory -Force -Path "$DIST\models\clip" | Out-Null

# App JAR (goes to lib/ — classpath)
Copy-Item "$PROJECT\target\labeling-vector-1.0.0-SNAPSHOT.jar" "$DIST\lib\labeling-vector.jar"

# Separate JavaFX JARs into modules/ (module-path) and rest into lib/ (classpath)
Get-ChildItem "$PROJECT\target\lib\*.jar" | ForEach-Object {
    if ($_.Name -like "javafx-*") {
        Copy-Item $_.FullName "$DIST\modules\"
    } else {
        Copy-Item $_.FullName "$DIST\lib\"
    }
}

$javafxCount = (Get-ChildItem "$DIST\modules\*.jar").Count
$libCount = (Get-ChildItem "$DIST\lib\*.jar").Count
Write-Host "  modules/ (JavaFX): $javafxCount JARs"
Write-Host "  lib/ (classpath):  $libCount JARs"

# CLIP vision model only (ViT-B-32.pt is offline-only, skip it)
Copy-Item "$PROJECT\models\clip\clip-vision.pt" "$DIST\models\clip\clip-vision.pt"
Write-Host "Done.`n"

# Step 4: Bundle JRE
Write-Host "[4/7] Creating trimmed JRE with jlink..."
if (Test-Path "$DIST\runtime") { Remove-Item -Recurse -Force "$DIST\runtime" }
& $JLINK `
    --add-modules java.base,java.compiler,java.datatransfer,java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.prefs,java.scripting,java.sql,java.xml,jdk.crypto.ec,jdk.httpserver,jdk.jsobject,jdk.unsupported,jdk.unsupported.desktop,jdk.xml.dom `
    --strip-debug `
    --no-man-pages `
    --no-header-files `
    --compress=2 `
    --output "$DIST\runtime"
if ($LASTEXITCODE -ne 0) { throw "jlink failed!" }
Write-Host "Done.`n"

# Step 5: Copy launcher
Write-Host "[5/7] Copying launcher script..."
Copy-Item "$PROJECT\dist-resources\run.bat" "$DIST\run.bat"
Write-Host "Done.`n"

# Step 6: Size report
Write-Host "[6/7] Size breakdown:"
$libSize = [math]::Round((Get-ChildItem "$DIST\lib" -Recurse -File | Measure-Object -Property Length -Sum).Sum / 1MB, 1)
$modelSize = [math]::Round((Get-ChildItem "$DIST\models" -Recurse -File | Measure-Object -Property Length -Sum).Sum / 1MB, 1)
$runtimeSize = [math]::Round((Get-ChildItem "$DIST\runtime" -Recurse -File | Measure-Object -Property Length -Sum).Sum / 1MB, 1)
$totalSize = [math]::Round((Get-ChildItem "$DIST" -Recurse -File | Measure-Object -Property Length -Sum).Sum / 1MB, 1)
Write-Host "  lib/:       $libSize MB"
Write-Host "  models/:    $modelSize MB"
Write-Host "  runtime/:   $runtimeSize MB"
Write-Host "  TOTAL:      $totalSize MB"
Write-Host ""

# Step 7: Create ZIP
Write-Host "[7/7] Creating ZIP archive..."
$zipPath = "$PROJECT\target\dist\Labeling-Vector.zip"
if (Test-Path $zipPath) { Remove-Item $zipPath }
Compress-Archive -Path $DIST -DestinationPath $zipPath -CompressionLevel Optimal
$zipSize = [math]::Round((Get-Item $zipPath).Length / 1MB, 1)
Write-Host "Done.`n"

Write-Host "============================================"
Write-Host " BUILD COMPLETE"
Write-Host " Folder:  $DIST"
Write-Host " ZIP:     $zipPath ($zipSize MB)"
Write-Host "============================================"
