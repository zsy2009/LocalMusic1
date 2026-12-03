namespace MusicCloudLauncher;

internal static class Program
{
    [STAThread]
    private static void Main()
    {
        ApplicationConfiguration.Initialize();
        using var instance = new Mutex(true, @"Local\MusicCloudLauncher", out var first);
        using var showWindow = new EventWaitHandle(false, EventResetMode.AutoReset, @"Local\MusicCloudLauncher.Show");
        if (!first)
        {
            showWindow.Set();
            return;
        }

        var directory = new DirectoryInfo(AppContext.BaseDirectory);
        while (directory is not null && !File.Exists(Path.Combine(directory.FullName, "backend", "main.py")))
            directory = directory.Parent;

        if (directory is null)
        {
            MessageBox.Show(
                "PROJECT_NOT_FOUND\n请从 MusicCloud 项目目录打开启动器。",
                "MusicCloud 启动器", MessageBoxButtons.OK, MessageBoxIcon.Error);
            return;
        }

        try
        {
            using var launcher = new LauncherForm(new ServiceMonitor(directory.FullName), showWindow);
            Application.Run(launcher);
        }
        catch (Exception error)
        {
            MessageBox.Show(LogText.Redact(error.Message), "MusicCloud 启动器",
                MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
    }
}
