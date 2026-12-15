@REM ============================================================================
@REM File: bin/canoe.bat
@REM Purpose: Windows Command Prompt launcher for Canoe. Builds build/canoe.classpath
@REM          automatically on first run if absent, then invokes canoe.server.CanoeMain
@REM          directly on the JVM with fast-startup C1 and SerialGC flags.
@REM ============================================================================
@echo off
setlocal EnableDelayedExpansion

for %%I in ("%~dp0..") do set "CANOE_ROOT=%%~fI"
set "CP_FILE=%CANOE_ROOT%\build\canoe.classpath"
set "JAR_FILE=%CANOE_ROOT%\build\libs\canoe.jar"

if not exist "%CP_FILE%" (
    call "%CANOE_ROOT%\gradlew.bat" -p "%CANOE_ROOT%" jar --quiet
    if errorlevel 1 exit /b 1
)
if not exist "%JAR_FILE%" (
    call "%CANOE_ROOT%\gradlew.bat" -p "%CANOE_ROOT%" jar --quiet
    if errorlevel 1 exit /b 1
)

for /f "usebackq delims=" %%C in ("%CP_FILE%") do set "CANOE_CP=%%C"

if defined JAVA_HOME (
    set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
) else (
    set "JAVA_EXE=java"
)

pushd "%CANOE_ROOT%"
"%JAVA_EXE%" -XX:TieredStopAtLevel=1 -XX:+UseSerialGC --enable-native-access=ALL-UNNAMED -cp "%CANOE_CP%" canoe.server.CanoeMain %*
set "EXIT_CODE=%ERRORLEVEL%"
popd
exit /b %EXIT_CODE%
