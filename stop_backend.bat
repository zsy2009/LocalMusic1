@echo off
setlocal EnableExtensions
set "LOG_FILE=D:\MusicCloud\backend\data\backend-startup.log"
if not exist "D:\MusicCloud\backend\data" mkdir "D:\MusicCloud\backend\data"
echo Stopping MusicCloud backend...
powershell -NoProfile -ExecutionPolicy Bypass -File "D:\MusicCloud\backend\stop_backend.ps1" -LogFile "%LOG_FILE%"
set "EXIT_CODE=%errorlevel%"
echo.
echo Stop command exited with code %EXIT_CODE%.
echo Log file: %LOG_FILE%
pause
exit /b %EXIT_CODE%
