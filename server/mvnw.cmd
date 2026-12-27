@echo off
@setlocal EnableExtensions EnableDelayedExpansion

set "SCRIPT_DIR=%~dp0"
if "%SCRIPT_DIR:~-1%"=="\" set "SCRIPT_DIR=%SCRIPT_DIR:~0,-1%"

set "MAVEN_PROJECTBASEDIR=%MAVEN_BASEDIR%"
if "%MAVEN_PROJECTBASEDIR%"=="" (
    set "MAVEN_PROJECTBASEDIR=%SCRIPT_DIR%"
)

set "WRAPPER_PROPS=%MAVEN_PROJECTBASEDIR%\.mvn\wrapper\maven-wrapper.properties"
if not exist "%WRAPPER_PROPS%" (
    echo Error: "%WRAPPER_PROPS%" not found. >&2
    exit /b 1
)

set "DISTRIBUTION_URL="
for /f "usebackq tokens=1,* delims==" %%A in ("%WRAPPER_PROPS%") do (
    if "%%A"=="distributionUrl" set "DISTRIBUTION_URL=%%B"
)
if "%DISTRIBUTION_URL%"=="" (
    echo Error: distributionUrl not found in "%WRAPPER_PROPS%". >&2
    exit /b 1
)

for %%F in ("%DISTRIBUTION_URL%") do set "DIST_ZIP_NAME=%%~nxF"
set "DIST_DIR_NAME=%DIST_ZIP_NAME:-bin.zip=%"

if "%USERPROFILE%"=="" (
    set "MVN_DISTS_DIR=%HOME%\.m2\wrapper\dists"
) else (
    set "MVN_DISTS_DIR=%USERPROFILE%\.m2\wrapper\dists"
)

set "MVN_EXTRACT_DIR=%MVN_DISTS_DIR%\%DIST_DIR_NAME%"
set "MVN_EXEC=%MVN_EXTRACT_DIR%\%DIST_DIR_NAME%\bin\mvn.cmd"

if not exist "%MVN_EXEC%" (
    echo Downloading Maven from %DISTRIBUTION_URL%...
    powershell -NoProfile -ExecutionPolicy Bypass -Command ^
        "$ErrorActionPreference='Stop'; [Net.ServicePointManager]::SecurityProtocol=[Net.SecurityProtocolType]::Tls12; New-Item -ItemType Directory -Force -Path '%MVN_EXTRACT_DIR%' | Out-Null; $zip=Join-Path '%MVN_EXTRACT_DIR%' '%DIST_ZIP_NAME%'; Invoke-WebRequest -Uri '%DISTRIBUTION_URL%' -OutFile $zip; Expand-Archive -Path $zip -DestinationPath '%MVN_EXTRACT_DIR%' -Force; Remove-Item -Force $zip"
    if errorlevel 1 (
        echo Error: failed to download or extract Maven distribution. >&2
        exit /b 1
    )
)

if not exist "%MVN_EXEC%" (
    echo Error: expected Maven executable not found at "%MVN_EXEC%". >&2
    exit /b 1
)

call "%MVN_EXEC%" %*
exit /b %ERRORLEVEL%
