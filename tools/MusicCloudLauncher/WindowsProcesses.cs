using System.Buffers.Binary;
using System.ComponentModel;
using System.Diagnostics;
using System.Net;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32.SafeHandles;

namespace MusicCloudLauncher;

internal sealed record ListeningPort(IPAddress Address, int Port, int ProcessId);
internal sealed record ProcessIdentity(int Id, DateTime StartedAt);
internal sealed record ProcessOutput(int ExitCode, string Output, string Error);

internal static class WindowsProcesses
{
    private const uint InsufficientBuffer = 122;
    private const int OwnerPidListenerTable = 3;

    [DllImport("iphlpapi.dll", ExactSpelling = true)]
    private static extern uint GetExtendedTcpTable(IntPtr rows, ref int bytes,
        [MarshalAs(UnmanagedType.Bool)] bool order, int addressFamily, int tableClass, uint reserved);

    internal static IReadOnlyList<ListeningPort> Listeners()
    {
        var ports = new List<ListeningPort>();
        ReadListeners(ports, 2, 24, 4, 4, 8, 20);
        ReadListeners(ports, 23, 56, 0, 16, 20, 52);
        return ports;
    }

    private static void ReadListeners(List<ListeningPort> ports, int family, int rowSize,
        int addressOffset, int addressLength, int portOffset, int pidOffset)
    {
        var bytes = 0;
        var code = GetExtendedTcpTable(IntPtr.Zero, ref bytes, false, family, OwnerPidListenerTable, 0);
        for (var attempt = 0; code == InsufficientBuffer && attempt < 3; attempt++)
        {
            var buffer = Marshal.AllocHGlobal(bytes);
            try
            {
                code = GetExtendedTcpTable(buffer, ref bytes, false, family, OwnerPidListenerTable, 0);
                if (code != 0)
                    continue;

                var count = Marshal.ReadInt32(buffer);
                var row = new byte[rowSize];
                for (var index = 0; index < count; index++)
                {
                    Marshal.Copy(buffer + sizeof(int) + rowSize * index, row, 0, rowSize);
                    var address = new IPAddress(row.AsSpan(addressOffset, addressLength));
                    var port = BinaryPrimitives.ReadUInt16BigEndian(row.AsSpan(portOffset, 2));
                    var pid = BinaryPrimitives.ReadInt32LittleEndian(row.AsSpan(pidOffset, 4));
                    ports.Add(new ListeningPort(address, port, pid));
                }
            }
            finally
            {
                Marshal.FreeHGlobal(buffer);
            }
        }

        if (code != 0)
            throw new Win32Exception((int)code);
    }

    internal static Process? OpenMatching(int? pid, string executable, ProcessIdentity? expected = null)
    {
        if (pid is null or <= 0)
            return null;

        Process? process = null;
        try
        {
            process = Process.GetProcessById(pid.Value);
            if (!process.HasExited
                && string.Equals(process.MainModule?.FileName, executable, StringComparison.OrdinalIgnoreCase)
                && (expected is null || Identity(process) == expected))
                return process;
        }
        catch (Exception error) when (error is ArgumentException or InvalidOperationException or Win32Exception)
        {
            // A listener can exit between reading the TCP table and opening its PID.
        }

        process?.Dispose();
        return null;
    }

    internal static ProcessIdentity Identity(Process process) => new(process.Id, process.StartTime);

    internal static ProcessStartInfo CaptureInfo(string executable, string directory)
    {
        return new ProcessStartInfo(executable)
        {
            WorkingDirectory = directory,
            UseShellExecute = false,
            CreateNoWindow = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8,
        };
    }

    internal static async Task<ProcessOutput> CaptureAsync(ProcessStartInfo info, TimeSpan limit)
    {
        using var timeout = new CancellationTokenSource(limit);
        using var process = Process.Start(info) ?? throw new InvalidOperationException("无法启动进程。");
        var output = process.StandardOutput.ReadToEndAsync(timeout.Token);
        var error = process.StandardError.ReadToEndAsync(timeout.Token);
        try
        {
            await process.WaitForExitAsync(timeout.Token);
            return new ProcessOutput(process.ExitCode, await output, await error);
        }
        catch (OperationCanceledException)
        {
            try
            {
                if (!process.HasExited)
                    process.Kill();
            }
            catch (InvalidOperationException) { }

            throw new TimeoutException($"等待进程响应超过 {limit.TotalSeconds:g} 秒。");
        }
    }

    internal static Child Start(string executable, string directory, string arguments,
        string logPrefix, Action<ProcessStartInfo>? configure = null)
    {
        const uint GenericRead = 0x80000000;
        const uint GenericWrite = 0x40000000;
        const uint CreateNew = 1;
        const uint OpenExisting = 3;
        const uint NoWindow = 0x08000000;
        const uint ExtendedStartupInfo = 0x00080000;
        const uint UnicodeEnvironment = 0x00000400;
        const uint UseStandardHandlesAndShowWindow = 0x00000101;
        const int InheritedHandleList = 0x00020002;

        using var input = OpenInheritable("NUL", GenericRead, OpenExisting);
        using var output = OpenInheritable(logPrefix + ".stdout.log", GenericWrite, CreateNew);
        using var error = OpenInheritable(logPrefix + ".stderr.log", GenericWrite, CreateNew);

        // File handles keep logs available after the launcher closes. Retaining
        // the process handle lets us read an exit code even for immediate exits.
        nint attributeBytes = 0;
        InitializeProcThreadAttributeList(IntPtr.Zero, 1, 0, ref attributeBytes);
        var attributeList = Marshal.AllocHGlobal(attributeBytes);
        var handles = IntPtr.Zero;
        var environment = IntPtr.Zero;
        var initialized = false;
        try
        {
            if (!InitializeProcThreadAttributeList(attributeList, 1, 0, ref attributeBytes))
                throw new Win32Exception();
            initialized = true;
            var inherited = new[] { input.DangerousGetHandle(), output.DangerousGetHandle(), error.DangerousGetHandle() };
            handles = Marshal.AllocHGlobal(inherited.Length * IntPtr.Size);
            Marshal.Copy(inherited, 0, handles, inherited.Length);
            if (!UpdateProcThreadAttribute(attributeList, 0, InheritedHandleList, handles,
                    (nuint)(inherited.Length * IntPtr.Size), IntPtr.Zero, IntPtr.Zero))
                throw new Win32Exception();

            environment = BuildEnvironment(configure);
            var startup = new StartupInfoEx
            {
                Info = new StartupInfo
                {
                    Size = (uint)Marshal.SizeOf<StartupInfoEx>(),
                    Flags = UseStandardHandlesAndShowWindow,
                    StandardInput = inherited[0],
                    StandardOutput = inherited[1],
                    StandardError = inherited[2],
                },
                Attributes = attributeList,
            };

            var command = new StringBuilder($"\"{executable}\" {arguments}");
            if (!CreateProcessW(executable, command, IntPtr.Zero, IntPtr.Zero, true,
                    NoWindow | ExtendedStartupInfo | UnicodeEnvironment, environment, directory, ref startup, out var created))
                throw new Win32Exception();
            using var thread = new SafeWaitHandle(created.Thread, ownsHandle: true);
            return new Child(created.ProcessId, new SafeProcessHandle(created.Process, ownsHandle: true));
        }
        finally
        {
            if (initialized)
                DeleteProcThreadAttributeList(attributeList);
            Marshal.FreeHGlobal(attributeList);
            Marshal.FreeHGlobal(handles);
            Marshal.FreeHGlobal(environment);
        }
    }

    private static SafeFileHandle OpenInheritable(string path, uint access, uint disposition)
    {
        var attributes = new SecurityAttributes
        {
            Length = (uint)Marshal.SizeOf<SecurityAttributes>(),
            InheritHandle = 1,
        };
        var handle = CreateFileW(path, access, 7, ref attributes, disposition, 0x80, IntPtr.Zero);
        if (!handle.IsInvalid)
            return handle;
        var error = Marshal.GetLastWin32Error();
        handle.Dispose();
        throw new Win32Exception(error, $"{new Win32Exception(error).Message} {path}");
    }

    private static IntPtr BuildEnvironment(Action<ProcessStartInfo>? configure)
    {
        if (configure is null)
            return IntPtr.Zero;
        var settings = new ProcessStartInfo();
        configure(settings);
        var block = string.Join('\0', settings.Environment
            .Where(item => item.Value is not null)
            .OrderBy(item => item.Key, StringComparer.OrdinalIgnoreCase)
            .Select(item => $"{item.Key}={item.Value}")) + "\0\0";
        return Marshal.StringToHGlobalUni(block);
    }

    internal sealed class Child(int id, SafeProcessHandle handle) : IDisposable
    {
        internal int Id { get; } = id;
        internal bool HasExited => Wait(0);

        internal int ExitCode => GetExitCodeProcess(handle, out var code)
            ? unchecked((int)code)
            : throw new Win32Exception();

        internal async Task StopAsync()
        {
            if (!HasExited && !TerminateProcess(handle, 1))
            {
                var error = Marshal.GetLastWin32Error();
                if (!HasExited)
                    throw new Win32Exception(error);
            }
            await WaitForExitAsync();
        }

        internal async Task WaitForExitAsync()
        {
            if (!await Task.Run(() => Wait(6000)))
                throw new TimeoutException("等待进程退出超过 6 秒。");
        }

        private bool Wait(uint timeout) => WaitForSingleObject(handle, timeout) switch
        {
            0 => true,
            258 => false,
            _ => throw new Win32Exception(),
        };

        public void Dispose() => handle.Dispose();
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct SecurityAttributes
    {
        internal uint Length;
        internal IntPtr Descriptor;
        internal int InheritHandle;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct StartupInfo
    {
        internal uint Size;
        internal IntPtr Reserved, Desktop, Title;
        internal uint X, Y, Width, Height, Columns, Rows, FillAttribute, Flags;
        internal ushort ShowWindow, ReservedBytes;
        internal IntPtr ReservedData, StandardInput, StandardOutput, StandardError;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct StartupInfoEx
    {
        internal StartupInfo Info;
        internal IntPtr Attributes;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct CreatedProcess
    {
        internal IntPtr Process, Thread;
        internal int ProcessId, ThreadId;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, ExactSpelling = true, SetLastError = true)]
    private static extern SafeFileHandle CreateFileW(string path, uint access, uint share,
        ref SecurityAttributes security, uint disposition, uint flags, IntPtr template);

    [DllImport("kernel32.dll", ExactSpelling = true, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool InitializeProcThreadAttributeList(IntPtr list, int count, int flags, ref nint size);

    [DllImport("kernel32.dll", ExactSpelling = true, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool UpdateProcThreadAttribute(IntPtr list, uint flags, nuint attribute, IntPtr value,
        nuint size, IntPtr previous, IntPtr returnSize);

    [DllImport("kernel32.dll", ExactSpelling = true)]
    private static extern void DeleteProcThreadAttributeList(IntPtr list);

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, ExactSpelling = true, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CreateProcessW(string executable, StringBuilder command, IntPtr processSecurity,
        IntPtr threadSecurity, [MarshalAs(UnmanagedType.Bool)] bool inheritHandles,
        uint flags, IntPtr environment, string directory, ref StartupInfoEx start, out CreatedProcess created);

    [DllImport("kernel32.dll", ExactSpelling = true, SetLastError = true)]
    private static extern uint WaitForSingleObject(SafeProcessHandle handle, uint timeout);

    [DllImport("kernel32.dll", ExactSpelling = true, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GetExitCodeProcess(SafeProcessHandle handle, out uint code);

    [DllImport("kernel32.dll", ExactSpelling = true, SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool TerminateProcess(SafeProcessHandle handle, uint code);
}
