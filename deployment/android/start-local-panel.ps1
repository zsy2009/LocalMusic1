param(
    [string]$Python = "C:\ProgramData\MusicCloudPython\python.exe",
    [ValidateRange(1024, 65535)][int]$Port = 8011
)

$ErrorActionPreference = "Stop"
$project = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$backend = Join-Path $project "backend"
$state = Join-Path $backend "data/android"
$env:PYTHONPATH = Join-Path $project ".venv/Lib/site-packages"
$env:MUSICCLOUD_ANDROID_STATE = $state
$env:MUSICCLOUD_DISABLE_SCHEDULER = "1"

$webOptions = @{
    FilePath = $Python
    ArgumentList = @("-m", "uvicorn", "main:app", "--host", "127.0.0.1", "--port", $Port,
        "--no-proxy-headers", "--no-access-log")
    WorkingDirectory = $backend
    PassThru = $true
    WindowStyle = "Hidden"
    RedirectStandardOutput = Join-Path $state "local-panel-output.log"
    RedirectStandardError = Join-Path $state "local-panel-error.log"
}

$server = Start-Process @webOptions
$server.WaitForExit()
exit $server.ExitCode
