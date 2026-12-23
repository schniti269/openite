@echo off
setlocal
cd /d "%~dp0"

echo Launching Minecraft 26.2 Fabric dev client with Openite...
echo Controls: [O] Open Openite Config Screen  ^|  [F8] Toggle Debug HUD  ^|  [P] Debug View

if exist "%~dp0gradlew.bat" (
    call "%~dp0gradlew.bat" runClient --no-daemon
) else (
    where gradle >nul 2>nul
    if errorlevel 1 (
        echo ERROR: Neither gradlew.bat nor 'gradle' on PATH was found.
        echo Please install Gradle 9+ and Java 25 ^(set JAVA_HOME^) and try again.
        pause
        exit /b 1
    )
    gradle runClient --no-daemon
)
pause
