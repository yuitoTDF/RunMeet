using System.Diagnostics;
using System.Net.Http.Headers;
using System.Reflection;
using System.Security.Cryptography;
using System.Text.Json.Nodes;

namespace RunMeet.Windows.Services;

public sealed record UpdateInfo(
    Version LatestVersion,
    string TagName,
    string ReleaseNotes,
    string HtmlUrl,
    string? AssetName,
    string? DownloadUrl,
    string? ChecksumsUrl,
    bool IsMsi);

public static class UpdateService
{
    private const string DefaultApiUrl = "https://api.github.com/repos/yuitoTDF/RunMeet/releases/latest";

    public static Version CurrentVersion
    {
        get
        {
            var v = Assembly.GetExecutingAssembly().GetName().Version;
            return v is null ? new Version(0, 3, 1) : new Version(v.Major, v.Minor, Math.Max(0, v.Build));
        }
    }

    public static string CurrentVersionDisplay => $"v{CurrentVersion.Major}.{CurrentVersion.Minor}.{CurrentVersion.Build}";

    public static async Task<UpdateInfo?> CheckForUpdateAsync(CancellationToken ct = default)
    {
        var url = Environment.GetEnvironmentVariable("RUNMEET_UPDATE_URL");
        if (string.IsNullOrWhiteSpace(url)) url = DefaultApiUrl;

        using var http = CreateHttpClient();
        using var resp = await http.GetAsync(url, ct);
        if (!resp.IsSuccessStatusCode) return null;

        var json = await resp.Content.ReadAsStringAsync(ct);
        var root = JsonNode.Parse(json)?.AsObject();
        if (root is null) return null;

        var tag = root["tag_name"]?.GetValue<string>()?.Trim() ?? "";
        var verStr = tag.TrimStart('v', 'V');
        if (!Version.TryParse(verStr, out var latest)) return null;

        var normalizedLatest = new Version(latest.Major, latest.Minor, Math.Max(0, latest.Build));
        if (normalizedLatest <= CurrentVersion) return null;

        string? msiName = null, msiUrl = null;
        string? zipName = null, zipUrl = null;
        string? checksumsUrl = null;

        if (root["assets"] is JsonArray assets)
        {
            foreach (var item in assets)
            {
                if (item is not JsonObject asset) continue;
                var name = asset["name"]?.GetValue<string>() ?? "";
                var dl = asset["browser_download_url"]?.GetValue<string>() ?? "";
                if (string.IsNullOrEmpty(name) || string.IsNullOrEmpty(dl)) continue;

                if (name.Equals("SHA256SUMS", StringComparison.OrdinalIgnoreCase))
                {
                    checksumsUrl = dl;
                }
                else if (name.EndsWith(".msi", StringComparison.OrdinalIgnoreCase) &&
                         name.Contains("win", StringComparison.OrdinalIgnoreCase))
                {
                    msiName = name;
                    msiUrl = dl;
                }
                else if (msiUrl is null && name.EndsWith(".msi", StringComparison.OrdinalIgnoreCase))
                {
                    msiName = name;
                    msiUrl = dl;
                }
                else if (name.EndsWith(".zip", StringComparison.OrdinalIgnoreCase) &&
                         name.Contains("win", StringComparison.OrdinalIgnoreCase))
                {
                    zipName = name;
                    zipUrl = dl;
                }
            }
        }

        var useMsi = msiUrl is not null;
        return new UpdateInfo(
            normalizedLatest,
            tag,
            root["body"]?.GetValue<string>() ?? "",
            root["html_url"]?.GetValue<string>() ?? "https://github.com/yuitoTDF/RunMeet/releases/latest",
            useMsi ? msiName : zipName,
            useMsi ? msiUrl : zipUrl,
            checksumsUrl,
            useMsi);
    }

    public static async Task<bool> DownloadAndLaunchInstallerAsync(
        UpdateInfo info,
        IProgress<double>? progress = null,
        CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(info.DownloadUrl) || !info.IsMsi)
        {
            Process.Start(new ProcessStartInfo(info.HtmlUrl) { UseShellExecute = true });
            return false;
        }

        var updateDir = Path.Combine(Path.GetTempPath(), "RunMeetUpdate");
        Directory.CreateDirectory(updateDir);
        var fileName = Path.GetFileName(info.AssetName ?? $"RunMeet-{info.TagName}-x64.msi");
        var destPath = Path.Combine(updateDir, fileName);

        using var http = CreateHttpClient();
        using (var resp = await http.GetAsync(info.DownloadUrl, HttpCompletionOption.ResponseHeadersRead, ct))
        {
            resp.EnsureSuccessStatusCode();
            var total = resp.Content.Headers.ContentLength ?? -1L;
            await using var src = await resp.Content.ReadAsStreamAsync(ct);
            await using var dst = File.Create(destPath);
            var buffer = new byte[81920];
            long read = 0;
            int n;
            while ((n = await src.ReadAsync(buffer, ct)) > 0)
            {
                await dst.WriteAsync(buffer.AsMemory(0, n), ct);
                read += n;
                if (total > 0) progress?.Report((double)read / total * 100.0);
            }
        }

        // Verify SHA-256 against SHA256SUMS if published alongside the release.
        if (!string.IsNullOrWhiteSpace(info.ChecksumsUrl))
        {
            try
            {
                var sums = await http.GetStringAsync(info.ChecksumsUrl, ct);
                var expectedLine = sums
                    .Split('\n', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries)
                    .FirstOrDefault(l => l.EndsWith(fileName, StringComparison.OrdinalIgnoreCase));
                if (!string.IsNullOrWhiteSpace(expectedLine))
                {
                    var expectedHash = expectedLine.Split(' ', StringSplitOptions.RemoveEmptyEntries)[0].ToLowerInvariant();
                    await using var fs = File.OpenRead(destPath);
                    var actualHash = Convert.ToHexString(await SHA256.HashDataAsync(fs, ct)).ToLowerInvariant();
                    if (!string.Equals(expectedHash, actualHash, StringComparison.OrdinalIgnoreCase))
                    {
                        File.Delete(destPath);
                        throw new InvalidOperationException("安装包校验失败（SHA-256 不匹配），已取消更新。");
                    }
                }
            }
            catch (InvalidOperationException) { throw; }
            catch { }
        }

        Process.Start(new ProcessStartInfo("msiexec.exe", $"/i \"{destPath}\" /passive")
        {
            UseShellExecute = true
        });
        return true;
    }

    private static HttpClient CreateHttpClient()
    {
        var http = new HttpClient { Timeout = TimeSpan.FromMinutes(10) };
        http.DefaultRequestHeaders.UserAgent.Add(new ProductInfoHeaderValue("RunMeet-Windows", $"{CurrentVersion.Major}.{CurrentVersion.Minor}.{CurrentVersion.Build}"));
        http.DefaultRequestHeaders.Accept.Add(new MediaTypeWithQualityHeaderValue("application/vnd.github+json"));
        return http;
    }
}
