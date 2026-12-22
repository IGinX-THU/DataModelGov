@echo off
setlocal enabledelayedexpansion

REM Data Model Governance - Simple Windows Stop Script
REM Stops the application running in the same directory

echo ==========================================
echo Data Model Governance - Stopping
echo ==========================================

REM Find and kill Java processes
echo Stopping application...

REM Kill by port 8080
for /f "tokens=5" %%i in ('netstat -ano ^| find ":8080"') do (
    echo Found process using port 8080: %%i
    taskkill /pid %%i /f
    goto :success
)

REM Kill by JAR name
for /f "tokens=2" %%i in ('tasklist /fi "imagename eq java.exe" /fo csv ^| findstr "data-model"') do (
    echo Found data-model process: %%i
    taskkill /pid %%i /f
    goto :success
)

:success
echo.
echo Application stop command sent
echo Please wait a few seconds for application to shut down

REM Wait and verify
timeout /t 3 /nobreak >nul

REM ===== Stop dmg-cpp engine (server + worker) =====
REM Java @PreDestroy 只停 dmg-server；dmg-worker 是独立进程，必须显式清理，
REM 否则下次启动会残留占用端口/资源。
if exist "%~dp0..\DataModelGov-cpp\bin\windows\dmg-server.exe" (
    echo Stopping dmg-worker...
    taskkill /im dmg-worker.exe /f /t >nul 2>&1
    echo Stopping dmg-server...
    taskkill /im dmg-server.exe /f /t >nul 2>&1
) else if exist "%~dp0..\DataModelGov-cpp\bin\dmg-server.exe" (
    echo Stopping dmg-worker...
    taskkill /im dmg-worker.exe /f /t >nul 2>&1
    echo Stopping dmg-server...
    taskkill /im dmg-server.exe /f /t >nul 2>&1
) else (
    echo Stopping dmg-worker/dmg-server by name...
    taskkill /im dmg-worker.exe /f /t >nul 2>&1
    taskkill /im dmg-server.exe /f /t >nul 2>&1
)

REM ===== Stop MATLAB daemon engines (follow application lifecycle) =====
set "RUN_DIR=%~dp0..\run"
if exist "%RUN_DIR%\matlab-daemon-*.pid" (
    for %%f in ("%RUN_DIR%\matlab-daemon-*.pid") do (
        for /f "usebackq" %%p in ("%%~ff") do (
            for /f "tokens=1" %%n in ('tasklist /fi "pid eq %%p" /fo csv ^| findstr /i "MATLAB"') do (
                echo Stopping MATLAB daemon engine pid %%p
                taskkill /pid %%p /f
            )
        )
        del /q "%%~ff"
    )
)

netstat -ano | find ":8080" >nul
if !errorlevel! equ 0 (
    echo WARNING: Application may still be running
) else (
    echo SUCCESS: Application stopped successfully
)

echo.
echo ==========================================
pause
