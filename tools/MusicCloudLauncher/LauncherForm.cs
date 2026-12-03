using System.Diagnostics;

namespace MusicCloudLauncher;

internal sealed class LauncherForm : Form
{
    private static readonly Color Page = Color.FromArgb(245, 247, 251);
    private static readonly Color Ink = Color.FromArgb(28, 40, 62);
    private static readonly Color Secondary = Color.FromArgb(75, 91, 117);
    private static readonly Color Accent = Color.FromArgb(35, 78, 157);

    private readonly ServiceMonitor _monitor;
    private readonly EventWaitHandle _showWindow;
    private readonly SemaphoreSlim _updateGate = new(1);
    private readonly System.Windows.Forms.Timer _timer = new() { Interval = 3000 };
    private readonly NotifyIcon _tray;
    private readonly ContextMenuStrip _trayMenu = new();
    private readonly Icon? _launcherIcon;
    private readonly Queue<string> _history = new();
    private readonly ServiceCard _backend;
    private readonly ServiceCard _wanji;
    private readonly Button _startAll;
    private readonly Button _stopAll;
    private readonly Button _restartAll;
    private readonly Button _refresh;
    private readonly ToolStripMenuItem _trayStart;
    private readonly ToolStripMenuItem _trayStop;
    private readonly ToolStripMenuItem _trayRestart;
    private readonly ToolStripMenuItem _trayExit;
    private readonly Label _activity = MakeLabel("", Secondary);
    private readonly Label _recentHttpError = MakeLabel("", Secondary);
    private readonly TabControl _tabs = new() { Dock = DockStyle.Fill };
    private readonly TextBox _backendLog = LogBox();
    private readonly TextBox _wanjiLog = LogBox();
    private readonly TextBox _launcherLog = LogBox();
    private ServiceLog? _backendFiles;
    private ServiceLog? _wanjiFiles;
    private MonitorStatus? _lastStatus;
    private RegisteredWaitHandle? _showRegistration;
    private bool _commandRunning;
    private bool _exiting;
    private bool _trayHintShown;
    private bool _resourcesDisposed;

    internal LauncherForm(ServiceMonitor monitor, EventWaitHandle showWindow)
    {
        _monitor = monitor;
        _showWindow = showWindow;
        Text = "MusicCloud 启动器";
        Font = new Font("Microsoft YaHei UI", 9F);
        StartPosition = FormStartPosition.CenterScreen;
        MinimumSize = new Size(790, 580);
        Size = new Size(930, 670);
        BackColor = Page;
        ForeColor = Ink;
        _launcherIcon = Icon.ExtractAssociatedIcon(Application.ExecutablePath);
        if (_launcherIcon is not null)
            Icon = _launcherIcon;

        _startAll = MakeButton("启动全部", () => RunAsync("正在启动服务…", StartBothAsync), primary: true);
        _stopAll = MakeButton("停止全部", () => RunAsync("正在停止服务…", StopBothAsync));
        _restartAll = MakeButton("重启全部", () => RunAsync("正在重启服务…", RestartBothAsync));
        _refresh = MakeButton("刷新状态", () => RefreshAsync(true));
        _backend = new ServiceCard("MusicCloud 后端", "127.0.0.1:8010", service: Service.Backend, serviceAction: ChangeService);
        _wanji = new ServiceCard("万吉", "IPv6 HTTPS  8443", service: Service.Wanji, serviceAction: ChangeService);

        var root = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 6, Padding = new Padding(18, 12, 18, 10) };
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 56));
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 40));
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 210));
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 35));
        root.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
        root.RowStyles.Add(new RowStyle(SizeType.Absolute, 26));
        Controls.Add(root);

        var titleRow = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, Margin = Padding.Empty };
        titleRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        titleRow.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        var title = MakeLabel("MusicCloud 启动器", Ink);
        title.Font = new Font(Font.FontFamily, 17F, FontStyle.Bold);
        titleRow.Controls.Add(title, 0, 0);
        titleRow.Controls.Add(ButtonRow(
            MakeButton("安卓开通", () => OpenAsync(ServiceMonitor.AndroidAdminUrl), primary: true),
            MakeButton("打开本机", () => OpenAsync(ServiceMonitor.LocalUrl)),
            MakeButton("打开公网", () => OpenAsync(ServiceMonitor.PublicUrl))), 1, 0);
        root.Controls.Add(titleRow, 0, 0);

        var actions = ButtonRow(_startAll, _stopAll, _restartAll, _refresh,
            MakeButton("收起到托盘", () => { HideToTray(); return Task.CompletedTask; }));
        root.Controls.Add(actions, 0, 1);

        var cards = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 1, Margin = Padding.Empty };
        cards.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
        cards.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 50));
        _backend.Margin = new Padding(0, 2, 6, 6);
        _wanji.Margin = new Padding(6, 2, 0, 6);
        cards.Controls.Add(_backend, 0, 0);
        cards.Controls.Add(_wanji, 1, 0);
        root.Controls.Add(cards, 0, 2);

        var logActions = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, Margin = Padding.Empty };
        logActions.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
        logActions.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
        logActions.Controls.Add(_recentHttpError, 0, 0);
        logActions.Controls.Add(ButtonRow(
            MakeButton("复制日志", CopyLogAsync),
            MakeButton("打开日志目录", OpenLogsAsync)), 1, 0);
        root.Controls.Add(logActions, 0, 3);

        AddLogTab("后端日志", _backendLog);
        AddLogTab("万吉日志", _wanjiLog);
        AddLogTab("启动器记录", _launcherLog);
        root.Controls.Add(_tabs, 0, 4);
        root.Controls.Add(_activity, 0, 5);

        _trayMenu.Items.Add("打开启动器", null, (_, _) => ShowFromTray());
        _trayStart = new ToolStripMenuItem("启动全部", null, async (_, _) => await RunAsync("正在启动服务…", StartBothAsync));
        _trayStop = new ToolStripMenuItem("停止全部", null, async (_, _) => await RunAsync("正在停止服务…", StopBothAsync));
        _trayRestart = new ToolStripMenuItem("重启全部", null, async (_, _) => await RunAsync("正在重启服务…", RestartBothAsync));
        _trayMenu.Items.AddRange([_trayStart, _trayStop, _trayRestart]);
        _trayMenu.Items.Add(new ToolStripSeparator());
        _trayMenu.Items.Add("安卓开通", null, async (_, _) => await OpenAsync(ServiceMonitor.AndroidAdminUrl));
        _trayMenu.Items.Add("打开公网", null, async (_, _) => await OpenAsync(ServiceMonitor.PublicUrl));
        _trayExit = new ToolStripMenuItem("退出启动器", null, (_, _) => ExitLauncher());
        _trayMenu.Items.Add(_trayExit);

        _tray = new NotifyIcon
        {
            ContextMenuStrip = _trayMenu,
            Icon = _launcherIcon ?? SystemIcons.Application,
            Text = Text,
            Visible = true,
        };
        _tray.DoubleClick += (_, _) => ShowFromTray();
        _tray.BalloonTipClicked += (_, _) => ShowFromTray();
        _timer.Tick += async (_, _) => await RefreshAsync(false);
        Resize += (_, _) => { if (WindowState == FormWindowState.Minimized) HideToTray(); };
        Shown += async (_, _) => await InitializeAsync();
        SetButtons();
    }

    private async Task InitializeAsync()
    {
        _showRegistration = ThreadPool.RegisterWaitForSingleObject(_showWindow, (_, _) =>
        {
            try
            {
                if (!IsDisposed && IsHandleCreated)
                    BeginInvoke(ShowFromTray);
            }
            catch (InvalidOperationException) { }
        }, null, Timeout.Infinite, executeOnlyOnce: false);

        _timer.Start();
        await RunAsync("正在检查并启动服务…", StartBothAsync);
    }

    private async Task StartBothAsync()
    {
        await _monitor.StartAsync(Service.Backend);
        await _monitor.StartAsync(Service.Wanji);
    }

    private async Task StopBothAsync()
    {
        await _monitor.StopAsync(Service.Wanji);
        await _monitor.StopAsync(Service.Backend);
    }

    private async Task RestartBothAsync()
    {
        await StopBothAsync();
        await StartBothAsync();
    }

    private Task ChangeService(Service service, string action) =>
        RunAsync($"正在{action}{ServiceName(service)}…", async () =>
        {
            if (action is "停止" or "重启")
                await _monitor.StopAsync(service);
            if (action is "启动" or "重启")
                await _monitor.StartAsync(service);
        });

    private async Task RunAsync(string description, Func<Task> command)
    {
        if (_commandRunning || _exiting)
            return;
        _commandRunning = true;
        _activity.Text = description;
        Record(description);
        SetButtons();
        await _updateGate.WaitAsync();
        try
        {
            // Refresh ownership before a user action, even when the displayed
            // status is older or the last refresh found a service starting.
            await _monitor.CheckAsync();
            await command();
            await UpdateAsync(true);
        }
        catch (Exception error)
        {
            ReportFailure("操作失败", error);
        }
        finally
        {
            _updateGate.Release();
            _commandRunning = false;
            if (!_exiting)
                SetButtons();
        }
    }

    private async Task RefreshAsync(bool database)
    {
        if (_commandRunning || _exiting || !_updateGate.Wait(0))
            return;
        _refresh.Enabled = false;
        try
        {
            await UpdateAsync(database);
        }
        catch (Exception error)
        {
            if (!_exiting)
                ReportFailure("状态检查失败", error);
        }
        finally
        {
            _updateGate.Release();
            if (!_exiting)
                SetButtons();
        }
    }

    private async Task UpdateAsync(bool database)
    {
        var status = await _monitor.CheckAsync(database);
        if (_exiting)
            return;
        CheckTransition(Service.Backend, _lastStatus?.Backend, status.Backend);
        CheckTransition(Service.Wanji, _lastStatus?.Wanji, status.Wanji);
        _lastStatus = status;
        _backend.Render(status.Backend, status.Database.Code, status.Database.Detail);
        _wanji.Render(status.Wanji, "源站 127.0.0.1:8010", "通过 IPv6 回环校验证书和代理响应。");
        _tray.Text = $"MusicCloud · 后端{HealthText(status.Backend.Health)} · 万吉{HealthText(status.Wanji.Health)}";
        _activity.Text = $"状态已更新  {DateTime.Now:HH:mm:ss}";
        _timer.Interval = status.Backend.Health == ServiceHealth.Starting || status.Wanji.Health == ServiceHealth.Starting
            ? 2000 : Visible ? 5000 : 15000;
        if (Visible)
            RenderLogs();
    }

    private void CheckTransition(Service service, ServiceStatus? before, ServiceStatus after)
    {
        if (before is not null && before.Health == after.Health && before.Code == after.Code && before.Pid == after.Pid)
            return;
        Record($"{ServiceName(service)}  {HealthText(after.Health)}  [{after.Code}]{Environment.NewLine}{after.Detail}");
        if (!Visible && after.Health == ServiceHealth.Problem)
            _tray.ShowBalloonTip(4000, ServiceName(service), $"{after.Code}  打开启动器查看日志", ToolTipIcon.Warning);
    }

    private void SetButtons()
    {
        var backend = _lastStatus?.Backend;
        var wanji = _lastStatus?.Wanji;
        var canStart = !_commandRunning && (backend?.CanStart == true || wanji?.CanStart == true);
        var canStop = !_commandRunning && (backend?.CanStop == true || wanji?.CanStop == true);
        _startAll.Enabled = _trayStart.Enabled = canStart;
        _stopAll.Enabled = _trayStop.Enabled = canStop;
        _restartAll.Enabled = _trayRestart.Enabled = canStop;
        _refresh.Enabled = !_commandRunning;
        _trayExit.Enabled = !_commandRunning;
        _backend.SetButtons(!_commandRunning, backend);
        _wanji.SetButtons(!_commandRunning, wanji);
    }

    private void RenderLogs()
    {
        _backendFiles = _monitor.Logs(Service.Backend);
        _wanjiFiles = _monitor.Logs(Service.Wanji);
        _recentHttpError.Text = LogText.LastHttpError(_backendFiles.Text);
        UpdateLog(_backendLog, FormatLog(_backendFiles));
        UpdateLog(_wanjiLog, FormatLog(_wanjiFiles));
        UpdateHistoryLog();
    }

    private static string FormatLog(ServiceLog log) =>
        log.Text.Length == 0 ? log.Title : $"{log.Title}{Environment.NewLine}{Environment.NewLine}{log.Text}";

    private void Record(string line)
    {
        _history.Enqueue($"[{DateTime.Now:HH:mm:ss}] {LogText.Redact(line)}");
        if (_history.Count > 100)
            _history.Dequeue();
        if (Visible)
            UpdateHistoryLog();
    }

    private void UpdateHistoryLog() =>
        UpdateLog(_launcherLog, string.Join(Environment.NewLine + Environment.NewLine, _history));

    private static void UpdateLog(TextBox box, string text)
    {
        if (box.Text == text)
            return;
        var start = box.SelectionStart;
        var length = box.SelectionLength;
        var follow = start + length >= box.TextLength && length == 0;
        box.Text = text;
        if (follow)
            box.Select(box.TextLength, 0);
        else
            box.Select(Math.Min(start, box.TextLength), Math.Min(length, Math.Max(0, box.TextLength - start)));
        box.ScrollToCaret();
    }

    private void ReportFailure(string title, Exception error)
    {
        _activity.Text = $"{title}  {LogText.LastLines(error.Message, 1)}";
        Record($"{title}{Environment.NewLine}{error.Message}");
    }

    private Task CopyLogAsync()
    {
        var box = _tabs.SelectedIndex switch { 1 => _wanjiLog, 2 => _launcherLog, _ => _backendLog };
        var text = box.SelectionLength == 0 ? box.Text : box.SelectedText;
        if (text.Length > 0)
        {
            try
            {
                Clipboard.SetText(text);
                _activity.Text = "已复制日志。";
            }
            catch (System.Runtime.InteropServices.ExternalException error)
            {
                ReportFailure("复制失败", error);
            }
        }
        return Task.CompletedTask;
    }

    private Task OpenLogsAsync()
    {
        var folder = _tabs.SelectedIndex switch
        {
            0 => _backendFiles?.Directory,
            1 => _wanjiFiles?.Directory,
            _ => _monitor.LogDirectory,
        };
        if (folder is null || !Directory.Exists(folder))
            folder = _monitor.LogDirectory;
        try
        {
            Directory.CreateDirectory(folder);
            return OpenAsync(folder);
        }
        catch (Exception error) when (error is IOException or UnauthorizedAccessException)
        {
            ReportFailure("无法打开日志目录", error);
            return Task.CompletedTask;
        }
    }

    private Task OpenAsync(string target)
    {
        try
        {
            using var result = Process.Start(new ProcessStartInfo(target) { UseShellExecute = true });
        }
        catch (Exception error) when (error is System.ComponentModel.Win32Exception or InvalidOperationException)
        {
            ReportFailure("无法打开", error);
        }
        return Task.CompletedTask;
    }

    private void HideToTray()
    {
        if (_exiting)
            return;
        Hide();
        _timer.Interval = 15000;
        if (!_trayHintShown)
        {
            _trayHintShown = true;
            _tray.ShowBalloonTip(3000, Text, "双击系统托盘图标可重新打开。", ToolTipIcon.Info);
        }
    }

    private void ShowFromTray()
    {
        if (_exiting)
            return;
        Show();
        WindowState = FormWindowState.Normal;
        Activate();
        _ = RefreshAsync(false);
    }

    private void ExitLauncher()
    {
        if (_commandRunning)
            return;
        _exiting = true;
        Close();
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        if (e.CloseReason == CloseReason.UserClosing && !_exiting)
        {
            e.Cancel = true;
            HideToTray();
        }
        else
        {
            _exiting = true;
            _timer.Stop();
            _tray.Visible = false;
        }
        base.OnFormClosing(e);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing && !_resourcesDisposed)
        {
            _resourcesDisposed = true;
            _showRegistration?.Unregister(null);
            _timer.Dispose();
            _tray.Dispose();
            _trayMenu.Dispose();
            _launcherIcon?.Dispose();
            _monitor.Dispose();
        }
        base.Dispose(disposing);
    }

    private void AddLogTab(string title, TextBox box)
    {
        var page = new TabPage(title) { BackColor = Color.White, Padding = new Padding(8, 6, 8, 8) };
        page.Controls.Add(box);
        _tabs.TabPages.Add(page);
    }

    private static string ServiceName(Service service) => service == Service.Backend ? "MusicCloud 后端" : "万吉";

    private static string HealthText(ServiceHealth health) => health switch
    {
        ServiceHealth.Running => "正常",
        ServiceHealth.Problem => "异常",
        ServiceHealth.Starting => "启动中",
        _ => "已停止",
    };

    private static Label MakeLabel(string text, Color color) => new()
    {
        Text = text, ForeColor = color, Dock = DockStyle.Fill, TextAlign = ContentAlignment.MiddleLeft,
        AutoEllipsis = true, UseMnemonic = false, Margin = Padding.Empty,
    };

    private static Button MakeButton(string text, Func<Task> click, bool primary = false)
    {
        var button = new Button
        {
            Text = text, AutoSize = true, Height = 30, MinimumSize = new Size(65, 29), FlatStyle = FlatStyle.Flat,
            Margin = new Padding(0, 2, 7, 2), Padding = new Padding(6, 0, 6, 0), UseVisualStyleBackColor = false,
            BackColor = primary ? Accent : Color.White, ForeColor = primary ? Color.White : Ink,
        };
        button.FlatAppearance.BorderColor = primary ? Accent : Color.FromArgb(204, 215, 232);
        if (primary)
        {
            button.EnabledChanged += (_, _) =>
            {
                button.BackColor = button.Enabled ? Accent : Color.FromArgb(229, 235, 246);
                button.FlatAppearance.BorderColor = button.Enabled ? Accent : Color.FromArgb(204, 215, 232);
            };
        }
        button.Click += async (_, _) => await click();
        return button;
    }

    private static FlowLayoutPanel ButtonRow(params Control[] buttons)
    {
        var row = new FlowLayoutPanel
        {
            AutoSize = true, WrapContents = false, Dock = DockStyle.Fill, Margin = Padding.Empty,
        };
        row.Controls.AddRange(buttons);
        return row;
    }

    private static TextBox LogBox() => new()
    {
        Dock = DockStyle.Fill, ReadOnly = true, Multiline = true, WordWrap = false, ScrollBars = ScrollBars.Both,
        Font = new Font("Consolas", 9.75F), BackColor = Color.White, ForeColor = Ink, BorderStyle = BorderStyle.None,
        AccessibleName = "日志内容",
    };

    private sealed class ServiceCard : Panel
    {
        private readonly Label _badge = MakeLabel("检查中", Secondary);
        private readonly Label _diagnostic = MakeLabel("", Ink);
        private readonly Label _detail = MakeLabel("正在读取状态…", Secondary);
        private readonly Label _extra = MakeLabel("", Secondary);
        private readonly Button _start;
        private readonly Button _stop;
        private readonly Button _restart;
        private readonly ToolTip _details = new();

        internal ServiceCard(string name, string endpoint, Service service, Func<Service, string, Task> serviceAction)
        {
            Dock = DockStyle.Fill;
            BackColor = Color.White;
            Padding = new Padding(14, 10, 12, 8);
            BorderStyle = BorderStyle.FixedSingle;
            var content = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 6, Margin = Padding.Empty };
            content.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            content.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 76));
            content.RowStyles.Add(new RowStyle(SizeType.Absolute, 33));
            content.RowStyles.Add(new RowStyle(SizeType.Absolute, 22));
            content.RowStyles.Add(new RowStyle(SizeType.Absolute, 24));
            content.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            content.RowStyles.Add(new RowStyle(SizeType.Absolute, 22));
            content.RowStyles.Add(new RowStyle(SizeType.Absolute, 35));
            Controls.Add(content);

            var nameLabel = MakeLabel(name, Ink);
            nameLabel.Font = new Font("Microsoft YaHei UI", 12F, FontStyle.Bold);
            content.Controls.Add(nameLabel, 0, 0);
            _badge.TextAlign = ContentAlignment.MiddleCenter;
            _badge.Margin = new Padding(0, 3, 0, 3);
            content.Controls.Add(_badge, 1, 0);
            AddWide(content, MakeLabel(endpoint, Secondary), 1);
            _diagnostic.Font = new Font("Consolas", 10F, FontStyle.Bold);
            AddWide(content, _diagnostic, 2);
            _detail.TextAlign = ContentAlignment.TopLeft;
            AddWide(content, _detail, 3);
            AddWide(content, _extra, 4);
            _start = MakeButton("启动", () => serviceAction(service, "启动"));
            _stop = MakeButton("停止", () => serviceAction(service, "停止"));
            _restart = MakeButton("重启", () => serviceAction(service, "重启"));
            foreach (var button in new[] { _start, _stop, _restart })
                button.AccessibleName = name + " " + button.Text;
            AddWide(content, ButtonRow(_start, _stop, _restart), 5);
        }

        internal void Render(ServiceStatus status, string extra, string extraDetail)
        {
            _badge.Text = HealthText(status.Health);
            (_badge.BackColor, _badge.ForeColor) = status.Health switch
            {
                ServiceHealth.Running => (Color.FromArgb(217, 248, 233), Color.FromArgb(13, 99, 57)),
                ServiceHealth.Problem => (Color.FromArgb(254, 230, 232), Color.FromArgb(158, 36, 44)),
                ServiceHealth.Starting => (Color.FromArgb(253, 243, 212), Color.FromArgb(120, 77, 14)),
                _ => (Color.FromArgb(235, 240, 248), Secondary),
            };
            _diagnostic.Text = status.Pid is int pid ? $"{status.Code}   PID {pid}" : status.Code;
            _detail.Text = status.Detail.Split('\n')[0].TrimEnd('\r');
            _extra.Text = extra;
            _details.SetToolTip(_detail, status.Detail);
            _details.SetToolTip(_extra, extraDetail);
        }

        internal void SetButtons(bool enabled, ServiceStatus? status)
        {
            _start.Enabled = enabled && status?.CanStart == true;
            _stop.Enabled = enabled && status?.CanStop == true;
            _restart.Enabled = _stop.Enabled;
        }

        protected override void Dispose(bool disposing)
        {
            if (disposing)
                _details.Dispose();
            base.Dispose(disposing);
        }

        private static void AddWide(TableLayoutPanel panel, Control control, int row)
        {
            panel.Controls.Add(control, 0, row);
            panel.SetColumnSpan(control, 2);
        }
    }
}
