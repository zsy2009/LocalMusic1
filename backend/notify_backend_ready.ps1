param(
    [string]$LogFile = "D:\MusicCloud\backend\data\backend-startup.log",
    [int]$TimeoutSeconds = 40
)

$ErrorActionPreference = "SilentlyContinue"

function Write-StartupLog {
    param([string]$Message)
    $dir = Split-Path -Parent $LogFile
    if (-not (Test-Path $dir)) {
        New-Item -ItemType Directory -Path $dir | Out-Null
    }
    Add-Content -Path $LogFile -Value "[$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')] $Message"
}

function Test-Url {
    param([string]$Url, [switch]$Insecure)
    $args = @("--noproxy", "*", "-sS", "-o", "NUL", "-w", "%{http_code}", "--max-time", "4")
    if ($Insecure) {
        $args += @("-k", "--ssl-no-revoke")
    }
    $args += $Url
    $code = & curl.exe @args 2>$null
    return $code -eq "200"
}

function Show-Notification {
    param([string]$Title, [string]$Text)
    Add-Type -AssemblyName System.Windows.Forms
    Add-Type -AssemblyName System.Drawing

    $notify = New-Object System.Windows.Forms.NotifyIcon
    $notify.Icon = [System.Drawing.SystemIcons]::Information
    $notify.Visible = $true
    $notify.BalloonTipIcon = [System.Windows.Forms.ToolTipIcon]::Info
    $notify.BalloonTipTitle = $Title
    $notify.BalloonTipText = $Text
    $notify.ShowBalloonTip(7000)
    Start-Sleep -Seconds 8
    $notify.Dispose()
}

$deadline = (Get-Date).AddSeconds($TimeoutSeconds)
$ipv4Ok = $false
$ipv6Ok = $false

while ((Get-Date) -lt $deadline) {
    if (-not $ipv4Ok) {
        $ipv4Ok = Test-Url "http://127.0.0.1:8000/"
    }
    if (-not $ipv6Ok) {
        $ipv6Ok = Test-Url "https://[::1]:8000/" -Insecure
    }
    if ($ipv4Ok -and $ipv6Ok) {
        Write-StartupLog "MusicCloud backend ready: IPv4 HTTP and IPv6 HTTPS are available."
        Show-Notification "MusicCloud started" "IPv4 HTTP: http://127.0.0.1:8000`nIPv6 HTTPS: https://[::1]:8000"
        exit 0
    }
    Start-Sleep -Seconds 1
}

$status = "MusicCloud startup check timed out. IPv4 HTTP=$ipv4Ok IPv6 HTTPS=$ipv6Ok"
Write-StartupLog $status
Show-Notification "MusicCloud startup warning" $status
exit 1
