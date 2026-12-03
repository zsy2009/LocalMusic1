param(
    [string]$Python = "C:\ProgramData\MusicCloudPython\python.exe",
    [string]$State = "",
    [ValidateRange(1024, 65535)][int]$HttpsPort = 8444
)
$ErrorActionPreference = "Stop"
$project = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
if (-not $State) { $State = Join-Path $project "backend/data/android" }
$State = (Resolve-Path -LiteralPath $State).Path
$config = Get-Content -LiteralPath (Join-Path $State "settings.json") -Raw | ConvertFrom-Json
$backendDir = Join-Path $project "backend"
$cert = Join-Path $State "server.pem"
$certKey = Join-Path $State "server-key.pem"
$identity = Join-Path $State "home_ed25519"
$knownHosts = (Join-Path $State "relay.known_hosts").Replace("\", "/")
$env:MUSICCLOUD_ANDROID_STATE = $State
$env:MUSICCLOUD_DISABLE_SCHEDULER = "1"
$env:PYTHONPATH = Join-Path $project ".venv/Lib/site-packages"

$webOptions = @{
    FilePath = $Python
    ArgumentList = @("-m", "uvicorn", "main:app", "--host", "127.0.0.1", "--port", $HttpsPort,
        "--ssl-certfile", ('"{0}"' -f $cert), "--ssl-keyfile", ('"{0}"' -f $certKey),
        "--no-proxy-headers", "--no-access-log")
    WorkingDirectory = $backendDir
    PassThru = $true
    WindowStyle = "Hidden"
    RedirectStandardOutput = Join-Path $State "home-web-output.log"
    RedirectStandardError = Join-Path $State "home-web-error.log"
}

$reverse = "127.0.0.1:$($config.relay_port):127.0.0.1:$HttpsPort"
$sshOptions = @{
    FilePath = (Get-Command ssh.exe).Source
    ArgumentList = @("-4", "-F", "none", "-N", "-T", "-p", [string]$config.ssh_port,
        "-o", "BatchMode=yes", "-o", "ExitOnForwardFailure=yes", "-o", "StrictHostKeyChecking=yes",
        "-o", ('"UserKnownHostsFile={0}"' -f $knownHosts), "-o", "GlobalKnownHostsFile=NUL",
        "-o", "ServerAliveInterval=15", "-o", "ServerAliveCountMax=3",
        "-o", "ConnectTimeout=8", "-o", "IdentitiesOnly=yes",
        "-i", ('"{0}"' -f $identity), "-R", $reverse, "musiccloud-home@$($config.ipv4)")
    PassThru = $true
    WindowStyle = "Hidden"
    RedirectStandardError = Join-Path $State "home-ssh-error.log"
}

$singleInstance = [Threading.Mutex]::new($false, "Local\MusicCloud-Android-$HttpsPort")
if (-not $singleInstance.WaitOne(0)) {
    $singleInstance.Dispose()
    return
}
try {
    while ($true) {
        $web = Start-Process @webOptions
        try {
            Start-Sleep -Seconds 2
            while (-not $web.HasExited) {
                $ssh = Start-Process @sshOptions
                try {
                    while (-not $ssh.WaitForExit(1000) -and -not $web.HasExited) { }
                }
                finally {
                    if (-not $ssh.HasExited) { Stop-Process -Id $ssh.Id }
                    $ssh.Dispose()
                }
                Start-Sleep -Seconds 3
            }
        }
        finally {
            if (-not $web.HasExited) { Stop-Process -Id $web.Id }
            $web.Dispose()
        }
        Start-Sleep -Seconds 3
    }
}
finally {
    $singleInstance.ReleaseMutex()
    $singleInstance.Dispose()
}
