@echo off
setlocal
set "JAVA_HOME=C:\Users\ian\.jdks\temurin-25"
set "PATH=%JAVA_HOME%\bin;C:\Users\ian\.jdks\gradle-9.9.4\bin;%PATH%"
cd /d "%~dp0"
echo Launching Minecraft 26.2 Fabric dev client with nvidium-lod-seedgen...
echo Controls: [O] Open 5-slider LOD Config Screen  ^|  [F8] Toggle Debug HUD
gradle runClient --no-daemon
pause
