param(
    [string]$LogFile = "D:\MusicCloud\backend\data\backend-startup.log"
)

$ErrorActionPreference = "SilentlyContinue"
$scriptPath = "D:\MusicCloud\backend\run_public.py"

function Write-StartupLog {
    param([string]$Message)
    $dir = Split-Path -Parent $LogFile
    if (-not (Test-Path $dir)) {
        New-Item -ItemType Directory -Path $dir | Out-Null
    }
    Add-Content -Path $LogFile -Value "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] $Message"
}

$targets = Get-CimInstance Win32_Process -Filter "Name = 'python.exe'" |
    Where-Object {
        $_.CommandLine -like "*$scriptPath*" -or
        $_.CommandLine -like "* run_public.py*"
    }

if (-not $targets) {
    Write-Host "MusicCloud backend is not running."
    Write-StartupLog "Stop requested: MusicCloud backend was not running."
    exit 0
}

foreach ($process in $targets) {
    Write-Host "Stopping PID $($process.ProcessId): $($process.CommandLine)"
    Write-StartupLog "Stopping MusicCloud backend PID $($process.ProcessId)."
    Stop-Process -Id $process.ProcessId -Force
}

Start-Sleep -Seconds 2

$remaining = Get-CimInstance Win32_Process -Filter "Name = 'python.exe'" |
    Where-Object {
        $_.CommandLine -like "*$scriptPath*" -or
        $_.CommandLine -like "* run_public.py*"
    }

if ($remaining) {
    Write-Host "Some MusicCloud backend processes are still running."
    Write-StartupLog "Stop failed: some MusicCloud backend processes are still running."
    exit 1
}

Write-Host "MusicCloud backend stopped."
Write-StartupLog "MusicCloud backend stopped."
exit 0
