@echo off
setlocal enabledelayedexpansion
set FOUND=0

for /f "tokens=5" %%a in ('netstat -ano ^| findstr ":8080 " ^| findstr "LISTENING"') do (
    set FOUND=1
    echo Stopping server on port 8080 (PID %%a)...
    taskkill /F /PID %%a >nul 2>&1
)

if "%FOUND%"=="0" (
    echo No server is currently running on port 8080.
) else (
    echo Server stopped.
)
endlocal
