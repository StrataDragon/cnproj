@echo off
setlocal
cd /d "%~dp0"

echo Compiling Java sources...
javac -Xlint:all PortScanner.java TestListener.java
if errorlevel 1 (
    echo Build failed.
    pause
    exit /b 1
)

if "%~1"=="" (
    echo Starting PortScanner GUI on http://127.0.0.1:7070 ...
    start "" "http://127.0.0.1:7070"
    java PortScanner --gui 7070
) else (
    java PortScanner %*
)
