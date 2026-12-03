using System.ComponentModel;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text.Json;

namespace MusicCloudLauncher;

internal enum Service { Backend, Wanji }
internal enum ServiceHealth { Stopped, Starting, Running, Problem }

internal sealed record ServiceStatus(ServiceHealth Health, string Code, string Detail, int? Pid,
    bool CanStart, bool CanStop);
internal sealed record DatabaseStatus(string Code, string Detail, bool Failed = false);
internal sealed record MonitorStatus(ServiceStatus Backend, ServiceStatus Wanji, DatabaseStatus Database);
internal sealed record Diagnostic(string Code, string Detail)
{
    internal static Diagnostic Backend(string text, string fallbackCode, string fallbackDetail)
    {
        var (code, detail) = text switch
        {
            _ when Has(text, "IM002") => ("ODBC_IM002", "找不到 SQL Server ODBC 驱动。"),
            _ when Has(text, "4060") => ("SQL_4060", "无法打开 MusicCloudDB。"),
            _ when Has(text, "18456") || Has(text, "28000") => ("SQL_18456", "SQL Server 拒绝当前 Windows 账号登录。"),
            _ when Has(text, "08001") || Has(text, "HYT00") => ("SQL_CONNECTION", "无法连接到 SQL Server，检查 MSSQLSERVER 服务。"),
            _ when Has(text, "42S02") => ("SQL_42S02", "MusicCloudDB 缺少曲库表。"),
            _ when Has(text, "ModuleNotFoundError") || Has(text, "ImportError") => ("PYTHON_IMPORT", "后端无法加载 Python 依赖。"),
            _ when Has(text, "未在 .env") => ("ENV_CONFIG", "后端缺少 .env 中的配置。"),
            _ when Has(text, "10048") => ("PORT_8010_IN_USE", "本机 8010 端口已被占用。"),
            _ => (fallbackCode, fallbackDetail),
        };

        var error = LogText.LastLines(text, 2);
        return new Diagnostic(code, string.IsNullOrWhiteSpace(error) ? detail : $"{detail}{Environment.NewLine}{error}");
    }

    private static bool Has(string text, string value) => text.Contains(value, StringComparison.OrdinalIgnoreCase);
}

internal sealed class ServiceMonitor : IDisposable
{
    internal const string LocalUrl = "http://127.0.0.1:8010/";
    internal const string AndroidAdminUrl = LocalUrl + "?panel=android#android-activation";
    internal const string PublicUrl = "https://music.httpstakanashihoshino.org:8443/";
    private const string ProbePath = "openapi.json?musiccloud_launcher=1";
    private const string DatabaseCode = """
        from database import get_db_connection
        conn = get_db_connection()
        try:
            cursor = conn.cursor()
            cursor.execute("SELECT TOP (0) SongID FROM dbo.Songs")
        finally:
            conn.close()
        """;

    private static readonly TimeSpan StartupLimit = TimeSpan.FromSeconds(12);
    private readonly string _backendDirectory;
    private readonly string _backendScript;
    private readonly string _dependencies;
    private readonly string _wanjiConfig;
    private readonly Slot _backend;
    private readonly Slot _wanji;
    private readonly HttpClient _localClient;
    private readonly HttpClient _proxyClient;
    private DateTime _nextDatabaseCheck;
    private DatabaseStatus _database = new("等待后端", "后端启动后检查 MusicCloudDB。");
    private ProcessIdentity? _databaseFor;

    internal ServiceMonitor(string root)
    {
        _backendDirectory = Path.Combine(root, "backend");
        _backendScript = Path.Combine(root, "tools", "MusicCloudLauncher", "run_backend.py");
        _dependencies = Path.Combine(root, ".venv", "Lib", "site-packages");
        var programData = Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData);
        var wanjiDirectory = Path.Combine(programData, "Wanji");
        _wanjiConfig = Path.Combine(wanjiDirectory, "luckyConf");
        LogDirectory = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "MusicCloud", "Launcher", "logs");

        var python = Path.Combine(programData, "MusicCloudPython", "python.exe");
        _backend = new Slot("backend", python, _backendDirectory, Quote(_backendScript), [8010]);
        _wanji = new Slot("wanji", Path.Combine(wanjiDirectory, "lucky.exe"), wanjiDirectory,
            $"-ds -cd {Quote(_wanjiConfig)}", [8443, 16601]);

        _localClient = MakeClient(false);
        _proxyClient = MakeClient(true);
    }

    internal string LogDirectory { get; }

    internal async Task<MonitorStatus> CheckAsync(bool refreshDatabase = false)
    {
        var ports = WindowsProcesses.Listeners();
        var backendCheck = InspectBackendAsync(ports);
        var wanjiCheck = InspectWanjiAsync(ports);
        var backend = await backendCheck;
        if (backend.Health == ServiceHealth.Running)
        {
            if (refreshDatabase || _databaseFor != _backend.Verified || DateTime.UtcNow >= _nextDatabaseCheck)
            {
                _database = await CheckDatabaseAsync();
                _databaseFor = _backend.Verified;
                _nextDatabaseCheck = DateTime.UtcNow.AddSeconds(30);
            }
            if (_database.Failed)
                backend = backend with { Health = ServiceHealth.Problem, Code = _database.Code, Detail = _database.Detail };
        }
        else
        {
            _databaseFor = null;
            _database = new DatabaseStatus("等待后端", "后端启动后检查 MusicCloudDB。");
        }
        return new MonitorStatus(backend, await wanjiCheck, _database);
    }

    internal async Task StartAsync(Service service)
    {
        var slot = GetSlot(service);
        slot.ObserveExit();
        if (slot.Child is not null || WindowsProcesses.Listeners().Any(port => slot.Ports.Contains(port.Port)))
            return;

        slot.Failure = CheckFiles(service, slot);
        slot.ExitCode = null;
        if (slot.Failure is not null)
            return;

        try
        {
            Directory.CreateDirectory(LogDirectory);
            var stamp = DateTime.Now.ToString("yyyyMMdd-HHmmss-ffff");
            var logPrefix = Path.Combine(LogDirectory, $"{slot.Name}-{stamp}");
            slot.OutputLog = logPrefix + ".stdout.log";
            slot.Deadline = DateTime.UtcNow + StartupLimit;
            Action<ProcessStartInfo>? configure = service == Service.Backend ? ConfigurePython : null;
            slot.Child = await Task.Run(() => WindowsProcesses.Start(
                slot.Executable, slot.Directory, slot.Arguments, logPrefix, configure));
        }
        catch (Exception error) when (error is Win32Exception or IOException or UnauthorizedAccessException
                                      or InvalidOperationException or TimeoutException or JsonException)
        {
            slot.Failure = new Diagnostic(slot.Code("START_FAILED"), LogText.Redact(error.Message));
        }
    }

    internal async Task StopAsync(Service service)
    {
        var slot = GetSlot(service);
        var stoppingPid = slot.Child?.Id ?? slot.Verified?.Id;
        try
        {
            if (slot.Child is not null)
            {
                await slot.Child.StopAsync();
            }
            else
            {
                using var process = WindowsProcesses.OpenMatching(slot.Verified?.Id, slot.Executable, slot.Verified);
                if (process is null)
                    return;
                try
                {
                    process.Kill();
                    using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(6));
                    await process.WaitForExitAsync(timeout.Token);
                }
                catch (InvalidOperationException) when (process.HasExited) { }
            }
            // Windows may still report the old listener right after the process exits.
            for (var attempt = 0; attempt < 20 && WindowsProcesses.Listeners()
                .Any(port => port.ProcessId == stoppingPid && slot.Ports.Contains(port.Port)); attempt++)
                await Task.Delay(100);
            slot.ClearProcess();
        }
        catch (Exception error) when (error is Win32Exception or InvalidOperationException or OperationCanceledException or TimeoutException)
        {
            slot.Failure = new Diagnostic(slot.Code("STOP_FAILED"), LogText.Redact(error.Message));
            throw new InvalidOperationException(slot.Failure.Detail, error);
        }
    }

    internal ServiceLog Logs(Service service)
    {
        var slot = GetSlot(service);
        if (slot.OutputLog is not null && File.Exists(slot.OutputLog))
            return LogText.ReadPair(slot.OutputLog);
        if (service == Service.Wanji)
            return LogText.ReadLogs(LogDirectory, slot.Name, Path.Combine(slot.Directory, "staged.stdout.log"));

        var data = Path.Combine(_backendDirectory, "data");
        IEnumerable<string> recovered = Directory.Exists(data)
            ? Directory.EnumerateFiles(data, "recovery-*.stdout.log")
            : [];
        return LogText.ReadLogs(LogDirectory, slot.Name, recovered.Append(Path.Combine(data, "backend-startup.log")).ToArray());
    }

    private Diagnostic? CheckFiles(Service service, Slot slot)
    {
        if (!File.Exists(slot.Executable))
            return new Diagnostic(slot.Code("EXECUTABLE_MISSING"), $"找不到启动程序（{slot.Executable}）。");
        if (service == Service.Backend)
        {
            if (!Directory.Exists(_dependencies) || !File.Exists(_backendScript))
                return new Diagnostic("BACKEND_FILES_MISSING", "找不到项目的 .venv 依赖或后端启动脚本。");
            if (!File.Exists(Path.Combine(_backendDirectory, ".env")))
                return new Diagnostic("ENV_CONFIG", "找不到 backend\\.env。");
        }
        else if (!new[] { "lucky_base.lkcf", "lucky_reverseproxy.lkcf", "lucky_ddns.lkcf", "lucky_ssl.lkcf" }
                    .All(name => File.Exists(Path.Combine(_wanjiConfig, name))))
        {
            return new Diagnostic("WANJI_CONFIG_MISSING", $"找不到完整的万吉配置（{_wanjiConfig}）。");
        }
        return null;
    }

    private async Task<ServiceStatus> InspectBackendAsync(IReadOnlyList<ListeningPort> ports)
    {
        _backend.ObserveExit();
        var listener = ports.FirstOrDefault(item => item.Port == 8010 && item.Address.Equals(IPAddress.Loopback));
        if (listener is null)
        {
            var other = ports.FirstOrDefault(item => item.Port == 8010);
            return other is null ? Idle(Service.Backend) : Conflict(_backend, other);
        }

        using var process = WindowsProcesses.OpenMatching(listener.ProcessId, _backend.Executable);
        if (process is null)
            return Conflict(_backend, listener);

        var identity = WindowsProcesses.Identity(process);
        var (healthy, diagnostic) = await ProbeAsync(_localClient, LocalUrl, "BACKEND");
        if (healthy)
        {
            Adopt(_backend, identity);
            return new ServiceStatus(ServiceHealth.Running, diagnostic.Code, "本机接口已就绪。", identity.Id, false, true);
        }

        if (DateTime.UtcNow < _backend.Deadline && _backend.Child?.Id == identity.Id)
            return new ServiceStatus(ServiceHealth.Starting, "等待接口", "后端已监听，等待 API 就绪。", identity.Id, false, true);

        var canStop = _backend.Verified == identity || _backend.Child?.Id == identity.Id;
        return new ServiceStatus(ServiceHealth.Problem, diagnostic.Code, diagnostic.Detail, identity.Id, false, canStop);
    }

    private async Task<ServiceStatus> InspectWanjiAsync(IReadOnlyList<ListeningPort> ports)
    {
        _wanji.ObserveExit();
        var https = ports.FirstOrDefault(item => item.Port == 8443 && item.Address.Equals(IPAddress.IPv6Any));
        var admin = ports.FirstOrDefault(item => item.Port == 16601 && item.Address.Equals(IPAddress.Loopback));
        using var process = WindowsProcesses.OpenMatching((admin ?? https)?.ProcessId, _wanji.Executable);
        var identity = process is null ? null : WindowsProcesses.Identity(process);
        if (identity is not null)
            Adopt(_wanji, identity);

        var conflict = ports.FirstOrDefault(item => _wanji.Ports.Contains(item.Port)
            && (item.ProcessId != identity?.Id
                || (item.Port == 8443 && !item.Address.Equals(IPAddress.IPv6Any))
                || (item.Port == 16601 && !item.Address.Equals(IPAddress.Loopback))));
        if (conflict is not null)
            return Conflict(_wanji, conflict);
        if (identity is null)
            return Idle(Service.Wanji);
        if (https is null)
            return new ServiceStatus(ServiceHealth.Problem, "WANJI_8443_NOT_LISTENING",
                "万吉进程已启动，IPv6 8443 尚未监听。", identity.Id, false, true);

        var (healthy, diagnostic) = await ProbeAsync(_proxyClient, PublicUrl, "WANJI");
        return new ServiceStatus(healthy ? ServiceHealth.Running : ServiceHealth.Problem,
            diagnostic.Code, healthy ? "IPv6 HTTPS、证书与本机转发正常。" : diagnostic.Detail, identity.Id, false, true);
    }

    private static void Adopt(Slot slot, ProcessIdentity identity)
    {
        if (slot.Verified != identity && slot.Child?.Id != identity.Id)
            slot.OutputLog = null;
        slot.Verified = identity;
        slot.ExitCode = null;
        slot.Failure = null;
    }

    private ServiceStatus Idle(Service service)
    {
        var slot = GetSlot(service);
        if (slot.Child is not null)
        {
            if (DateTime.UtcNow < slot.Deadline)
                return new ServiceStatus(ServiceHealth.Starting, "等待监听", "已启动进程，正在等待端口。", slot.Child.Id, false, true);
            return new ServiceStatus(ServiceHealth.Problem, slot.Code("LISTEN_TIMEOUT"),
                "进程已启动，端口尚未监听。请查看日志。", slot.Child.Id, false, true);
        }

        if (slot.ExitCode is int code)
        {
            var label = $"进程已退出（退出码 {code}）。";
            var log = Logs(service);
            var diagnostic = service == Service.Backend
                ? Diagnostic.Backend(log.Error.Length > 0 ? log.Error : log.Text, slot.Code("EXITED"), label)
                : new Diagnostic(slot.Code("EXITED"), LogText.LastLines(log.Error, 2));
            var detail = diagnostic.Detail.Contains(label, StringComparison.Ordinal)
                ? diagnostic.Detail
                : $"{label} {diagnostic.Detail}";
            return new ServiceStatus(ServiceHealth.Problem, diagnostic.Code, detail, null, true, false);
        }

        if (slot.Verified is not null)
        {
            using var process = WindowsProcesses.OpenMatching(slot.Verified.Id, slot.Executable, slot.Verified);
            if (process is not null)
                return new ServiceStatus(ServiceHealth.Problem, slot.Code("NOT_LISTENING"),
                    "进程仍在运行，服务端口未监听。", process.Id, false, true);
            slot.Verified = null;
            slot.Failure ??= new Diagnostic(slot.Code("EXITED"), "之前运行的进程已结束，请查看最近的日志。");
        }

        var issue = slot.Failure ?? CheckFiles(service, slot);
        return issue is null
            ? new ServiceStatus(ServiceHealth.Stopped, "已停止", "可以从启动器启动。", null, true, false)
            : new ServiceStatus(ServiceHealth.Problem, issue.Code, issue.Detail, null, true, false);
    }

    private static ServiceStatus Conflict(Slot slot, ListeningPort port)
    {
        var owner = slot.Child?.Id ?? slot.Verified?.Id;
        return new ServiceStatus(ServiceHealth.Problem, $"PORT_{port.Port}_IN_USE",
            $"端口 {port.Port} 的监听与本项目配置不符，当前 PID 为 {port.ProcessId}。",
            owner, false, owner is not null);
    }

    private static async Task<(bool Healthy, Diagnostic Status)> ProbeAsync(HttpClient client, string endpoint, string code)
    {
        try
        {
            using var response = await client.GetAsync(endpoint + ProbePath);
            var number = (int)response.StatusCode;
            if (!response.IsSuccessStatusCode)
            {
                return (false, new Diagnostic($"HTTP {number}", code == "WANJI"
                    ? $"万吉已监听，发往 MusicCloud 的请求返回 HTTP {number}。"
                    : $"后端接口返回 HTTP {number}。"));
            }

            using var document = JsonDocument.Parse(await response.Content.ReadAsStreamAsync());
            if (document.RootElement.ValueKind == JsonValueKind.Object
                && document.RootElement.TryGetProperty("info", out var info) && info.ValueKind == JsonValueKind.Object
                && info.TryGetProperty("title", out var title) && title.ValueKind == JsonValueKind.String
                && title.GetString() == "MusicCloud API")
                return (true, new Diagnostic($"HTTP {number}", ""));
            return (false, new Diagnostic(code + "_UNEXPECTED_RESPONSE", "端口返回的 API 与 MusicCloud 不匹配。"));
        }
        catch (HttpRequestException error) when (error.HttpRequestError == HttpRequestError.SecureConnectionError)
        {
            return (false, new Diagnostic("WANJI_TLS_ERROR", "HTTPS 握手失败，请检查万吉的证书、域名和有效期。"));
        }
        catch (JsonException)
        {
            return (false, new Diagnostic(code + "_UNEXPECTED_RESPONSE", "端口未返回有效的 MusicCloud API 信息。"));
        }
        catch (Exception error) when (error is HttpRequestException or OperationCanceledException)
        {
            return (false, new Diagnostic(code + "_NO_RESPONSE", "服务端口已监听，HTTP 检查无响应。"));
        }
    }

    private async Task<DatabaseStatus> CheckDatabaseAsync()
    {
        try
        {
            var info = WindowsProcesses.CaptureInfo(_backend.Executable, _backendDirectory);
            ConfigurePython(info);
            info.ArgumentList.Add("-c");
            info.ArgumentList.Add(DatabaseCode);
            var result = await WindowsProcesses.CaptureAsync(info, TimeSpan.FromSeconds(5));
            if (result.ExitCode == 0)
                return new DatabaseStatus("SQL 已连接", "当前 Windows 账号可访问 MusicCloudDB。");
            var diagnostic = Diagnostic.Backend(result.Error, "SQL_QUERY_FAILED", "MusicCloudDB 查询失败。");
            return new DatabaseStatus(diagnostic.Code, diagnostic.Detail, true);
        }
        catch (TimeoutException)
        {
            return new DatabaseStatus("SQL_TIMEOUT", "数据库检查超时，请查看 MSSQLSERVER 服务。", true);
        }
        catch (Exception error) when (error is Win32Exception or InvalidOperationException or UnauthorizedAccessException)
        {
            return new DatabaseStatus("SQL_CHECK_FAILED", LogText.Redact(error.Message), true);
        }
    }

    private void ConfigurePython(ProcessStartInfo info)
    {
        info.Environment["PYTHONPATH"] = _dependencies;
        info.Environment["PYTHONUTF8"] = "1";
        info.Environment["PYTHONUNBUFFERED"] = "1";
        info.Environment["PYTHONDONTWRITEBYTECODE"] = "1";
        info.Environment["MUSICCLOUD_DISABLE_SCHEDULER"] = "1";
    }

    private static HttpClient MakeClient(bool proxy)
    {
        var handler = new SocketsHttpHandler { UseProxy = false, AllowAutoRedirect = false };
        if (proxy)
        {
            // Keep the public hostname for Host and TLS verification, while
            // reaching this machine directly for the routine health checks.
            handler.ConnectCallback = async (context, cancellation) =>
            {
                var socket = new Socket(AddressFamily.InterNetworkV6, SocketType.Stream, ProtocolType.Tcp);
                try
                {
                    await socket.ConnectAsync(IPAddress.IPv6Loopback, context.DnsEndPoint.Port, cancellation);
                    return new NetworkStream(socket, ownsSocket: true);
                }
                catch
                {
                    socket.Dispose();
                    throw;
                }
            };
        }
        return new HttpClient(handler)
        {
            Timeout = TimeSpan.FromSeconds(3),
            MaxResponseContentBufferSize = 1024 * 1024,
        };
    }

    private Slot GetSlot(Service service) => service == Service.Backend ? _backend : _wanji;
    private static string Quote(string value) => $"\"{value}\"";

    public void Dispose()
    {
        _backend.Child?.Dispose();
        _wanji.Child?.Dispose();
        _localClient.Dispose();
        _proxyClient.Dispose();
    }

    private sealed class Slot(string name, string executable, string directory, string arguments, int[] ports)
    {
        internal string Name { get; } = name;
        internal string Executable { get; } = executable;
        internal string Directory { get; } = directory;
        internal string Arguments { get; } = arguments;
        internal int[] Ports { get; } = ports;
        internal WindowsProcesses.Child? Child { get; set; }
        internal ProcessIdentity? Verified { get; set; }
        internal Diagnostic? Failure { get; set; }
        internal int? ExitCode { get; set; }
        internal DateTime Deadline { get; set; }
        internal string? OutputLog { get; set; }

        internal string Code(string reason) => $"{Name.ToUpperInvariant()}_{reason}";

        internal void ObserveExit()
        {
            if (Child is not { HasExited: true })
                return;
            ExitCode = Child.ExitCode;
            Child.Dispose();
            Child = null;
            Verified = null;
        }

        internal void ClearProcess()
        {
            Child?.Dispose();
            Child = null;
            Verified = null;
            Failure = null;
            ExitCode = null;
            Deadline = DateTime.MinValue;
        }
    }
}
