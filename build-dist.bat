@echo off
setlocal enabledelayedexpansion

echo ============================================
echo  Labeling-Vector Portable Distribution Build
echo ============================================
echo.

set JAVA_HOME=C:\Program Files\Eclipse Adoptium\jdk-17.0.15.6-hotspot
set MVN=C:\tools\apache-maven-3.9.6\bin\mvn.cmd
set DIST=target\dist\Labeling-Vector
set JLINK="%JAVA_HOME%\bin\jlink.exe"

echo [1/6] Cleaning old build...
if exist target\dist rmdir /s /q target\dist
echo Done.
echo.

echo [2/6] Building JAR and collecting dependencies...
call "%MVN%" package -DskipTests -q
if errorlevel 1 (
    echo ERROR: Maven build failed!
    exit /b 1
)
echo Done.
echo.

echo [3/6] Assembling distribution folder...
mkdir "%DIST%\lib" 2>nul
mkdir "%DIST%\models\clip" 2>nul

:: Copy app JAR
copy /y target\labeling-vector-1.0.0-SNAPSHOT.jar "%DIST%\lib\labeling-vector.jar" >nul

:: Copy all dependency JARs
xcopy /y /q target\lib\*.jar "%DIST%\lib\" >nul

:: Copy CLIP vision model only (skip ViT-B-32.pt which is offline-only)
copy /y models\clip\clip-vision.pt "%DIST%\models\clip\clip-vision.pt" >nul

:: Copy resources that are loaded from working directory
xcopy /y /q src\main\resources\*.* "%DIST%\resources\" >nul 2>nul
echo Done.
echo.

echo [4/6] Creating trimmed JRE with jlink...
if exist "%DIST%\runtime" rmdir /s /q "%DIST%\runtime"
%JLINK% ^
    --add-modules java.base,java.desktop,java.logging,java.management,java.naming,java.net.http,java.sql,java.xml,jdk.httpserver,jdk.unsupported ^
    --strip-debug ^
    --no-man-pages ^
    --no-header-files ^
    --compress=2 ^
    --output "%DIST%\runtime"
if errorlevel 1 (
    echo ERROR: jlink failed!
    exit /b 1
)
echo Done.
echo.

echo [5/6] Creating launcher scripts...

:: Create run.bat
(
echo @echo off
echo setlocal
echo cd /d "%%~dp0"
echo echo Starting Labeling-Vector...
echo "%%~dp0runtime\bin\java.exe" ^
echo   --module-path "%%~dp0lib" ^
echo   --add-modules ALL-MODULE-PATH ^
echo   --add-reads com.labelingvector=ALL-UNNAMED ^
echo   --add-opens java.base/java.lang=ALL-UNNAMED ^
echo   --add-opens java.base/java.nio=ALL-UNNAMED ^
echo   -Xmx4g -Xms512m ^
echo   -Duser.dir="%%~dp0." ^
echo   -m com.labelingvector/com.labelingvector.App
echo if errorlevel 1 pause
) > "%DIST%\run.bat"

echo Done.
echo.

echo [6/6] Measuring sizes...
echo.
echo --- Size breakdown ---
for /f %%a in ('powershell -command "(Get-ChildItem '%DIST%\lib' -Recurse -File | Measure-Object -Property Length -Sum).Sum / 1MB"') do echo   lib/:       %%a MB
for /f %%a in ('powershell -command "(Get-ChildItem '%DIST%\models' -Recurse -File | Measure-Object -Property Length -Sum).Sum / 1MB"') do echo   models/:    %%a MB
for /f %%a in ('powershell -command "(Get-ChildItem '%DIST%\runtime' -Recurse -File | Measure-Object -Property Length -Sum).Sum / 1MB"') do echo   runtime/:   %%a MB
for /f %%a in ('powershell -command "(Get-ChildItem '%DIST%' -Recurse -File | Measure-Object -Property Length -Sum).Sum / 1MB"') do echo   TOTAL:      %%a MB
echo.
echo ============================================
echo  Build complete: %DIST%
echo  Now run: powershell Compress-Archive -Path '%DIST%' -DestinationPath 'target\dist\Labeling-Vector.zip'
echo ============================================

endlocal
