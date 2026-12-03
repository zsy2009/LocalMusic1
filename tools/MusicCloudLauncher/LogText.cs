using System.Text;
using System.Text.RegularExpressions;

namespace MusicCloudLauncher;

internal sealed record ServiceLog(string Title, string Directory, string Text, string Error);

internal static class LogText
{
    private const int MaxTailBytes = 32 * 1024;
    private static readonly Encoding Utf8 = new UTF8Encoding(false, true);
    private static readonly Encoding LegacyChinese;
    private static readonly Regex Secret = new(
        @"([?&](?:token|access_token|refresh_token|api_key|apikey|key|appid|password)=)[^&\s""']+|(\bBearer\s+)[^\s""']+",
        RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);
    private static readonly Regex AccessError = new(
        @"""(?:GET|HEAD|POST|PUT|DELETE|PATCH|OPTIONS) (?<target>\S+) HTTP/\d(?:\.\d)?"" (?<code>[45]\d\d)",
        RegexOptions.CultureInvariant);

    static LogText()
    {
        Encoding.RegisterProvider(CodePagesEncodingProvider.Instance);
        LegacyChinese = Encoding.GetEncoding(936);
    }

    internal static string Redact(string text) =>
        Secret.Replace(text, match => match.Groups[1].Value + match.Groups[2].Value + "[已隐藏]");

    internal static string LastLines(string text, int count) =>
        string.Join(Environment.NewLine, Redact(text).Trim().Split('\n')
            .TakeLast(count).Select(line => line.TrimEnd('\r')));

    internal static string LastHttpError(string text)
    {
        var requests = AccessError.Matches(text);
        if (requests.Count == 0)
            return "最近的后端日志暂无 HTTP 4xx / 5xx。";

        var request = requests[^1];
        var target = request.Groups["target"].Value.Split('?')[0];
        return $"最近请求异常  HTTP {request.Groups["code"].Value}  {target}";
    }

    internal static ServiceLog ReadLogs(string logDirectory, string prefix, params string[] otherLogs)
    {
        var stdout = Directory.Exists(logDirectory)
            ? Directory.EnumerateFiles(logDirectory, $"{prefix}-*.stdout.log")
            : Enumerable.Empty<string>();

        var path = stdout.Concat(otherLogs)
            .Where(File.Exists)
            .OrderByDescending(LastWrite)
            .FirstOrDefault();

        return path is null
            ? new ServiceLog("暂无日志", logDirectory, "", "")
            : ReadPair(path);
    }

    internal static ServiceLog ReadPair(string output)
    {
        var error = output.EndsWith(".stdout.log", StringComparison.OrdinalIgnoreCase)
            ? output[..^".stdout.log".Length] + ".stderr.log"
            : null;
        var stdout = Tail(output);
        var stderr = error is null ? "" : Tail(error);
        var content = error is null
            ? stdout
            : string.Join(Environment.NewLine + Environment.NewLine,
                new[] { stdout.Length == 0 ? "" : $"[标准输出]{Environment.NewLine}{stdout}",
                        stderr.Length == 0 ? "" : $"[错误输出]{Environment.NewLine}{stderr}" }
                    .Where(part => part.Length > 0));

        return new ServiceLog(Path.GetFileName(output), Path.GetDirectoryName(output)!, content, stderr);
    }

    private static DateTime LastWrite(string path)
    {
        var time = File.GetLastWriteTimeUtc(path);
        if (!path.EndsWith(".stdout.log", StringComparison.OrdinalIgnoreCase))
            return time;
        var otherTime = File.GetLastWriteTimeUtc(path[..^".stdout.log".Length] + ".stderr.log");
        return time > otherTime ? time : otherTime;
    }

    private static string Tail(string path)
    {
        try
        {
            using var stream = new FileStream(path, FileMode.Open, FileAccess.Read,
                FileShare.ReadWrite | FileShare.Delete);
            var length = (int)Math.Min(stream.Length, MaxTailBytes);
            var start = stream.Length - length;
            stream.Seek(start, SeekOrigin.Begin);
            var data = new byte[length];
            stream.ReadExactly(data);
            var offset = start == 0 ? 0 : Array.IndexOf(data, (byte)'\n') + 1;
            string text;
            try
            {
                text = Utf8.GetString(data, offset, data.Length - offset);
            }
            catch (DecoderFallbackException)
            {
                text = LegacyChinese.GetString(data, offset, data.Length - offset);
            }

            var lines = Redact(text).Trim('\uFEFF', '\r', '\n').Split('\n')
                .Where(line => !line.Contains("GET /openapi.json?musiccloud_launcher=1 HTTP/", StringComparison.Ordinal)
                               || AccessError.IsMatch(line));
            return string.Join(Environment.NewLine, lines.Select(line => line.TrimEnd('\r')));
        }
        catch (IOException) { return ""; }
        catch (UnauthorizedAccessException) { return ""; }
    }
}
