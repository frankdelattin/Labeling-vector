@echo off
setlocal
cd /d "%~dp0"
echo Starting Labeling-Vector...
"%~dp0runtime\bin\java.exe" ^
  --module-path "%~dp0modules" ^
  --add-modules javafx.controls,javafx.fxml,javafx.swing ^
  -cp "%~dp0lib\*" ^
  --add-opens java.base/java.lang=ALL-UNNAMED ^
  --add-opens java.base/java.nio=ALL-UNNAMED ^
  --add-opens java.base/sun.nio.ch=ALL-UNNAMED ^
  -Xmx4g -Xms512m ^
  com.labelingvector.App
if errorlevel 1 (
    echo.
    echo ERROR: Application failed to start. Press any key to close.
    pause >nul
)
endlocal
