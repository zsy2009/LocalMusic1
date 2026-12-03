@echo off
setlocal EnableExtensions
cd /d D:\MusicCloud\backend
if not exist data mkdir data
echo.>> data\backend-service.log
echo ===== %date% %time% run_service.bat =====>> data\backend-service.log
set "MUSICCLOUD_PORT=8000"
set "MUSICCLOUD_IPV4_HOST=0.0.0.0"
set "MUSICCLOUD_IPV6_HOST=::"
set "MUSICCLOUD_RELOAD=0"
rem IPv4 keeps HTTP on 8000; IPv6 uses HTTPS on 8000.
set "PYTHONPATH=D:\MusicCloud\.venv\Lib\site-packages"
if not exist "C:\ProgramData\MusicCloudPython\python.exe" (
    echo [%date% %time%] Python runtime missing: C:\ProgramData\MusicCloudPython\python.exe>> data\backend-service.log
    exit /b 1
)
powershell -NoProfile -ExecutionPolicy Bypass -Command "if (Get-NetTCPConnection -State Listen -LocalPort 8000 -ErrorAction SilentlyContinue) { exit 10 }"
if "%errorlevel%"=="10" (
    echo [%date% %time%] Port 8000 is already in use; service start aborted.>> data\backend-service.log
    exit /b 10
)
"C:\ProgramData\MusicCloudPython\python.exe" run_public.py >> data\backend-service.log 2>&1
set "EXIT_CODE=%errorlevel%"
echo [%date% %time%] run_service.bat exited with code %EXIT_CODE%.>> data\backend-service.log
exit /b %EXIT_CODE%
