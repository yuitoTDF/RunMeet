using System.Net.Http.Headers;
using System.Text.Json.Nodes;

namespace RunMeet.Windows.Services;

public sealed record HostedMeetingResult(
    string InviteUrl,
    string Title,
    string Address,
    string MeetingId,
    string? QrBase64);

/// <summary>
/// Client-side Quick Host ("便捷开会") client for RunMeet server admin API:
/// POST /address, POST /start, POST /end, GET /status.
/// </summary>
public static class HostMeetingService
{
    public static async Task<HostedMeetingResult> StartOrAttachAsync(
        string serverAddress,
        string adminKey,
        string title,
        CancellationToken ct = default)
    {
        var addr = NormalizeAddress(serverAddress);
        var key = adminKey.Trim();
        var topic = title.Trim();
        if (string.IsNullOrEmpty(addr)) throw new ArgumentException("请填写服务器地址（例如 127.0.0.1:8443 或公网 IP:8443）");
        if (string.IsNullOrEmpty(key)) throw new ArgumentException("请填写服务器管理密钥（admin.key）");
        if (string.IsNullOrEmpty(topic)) topic = "即时会议";

        using var http = CreateAdminClient(key);
        var baseUrl = $"https://{addr}";

        // 1. Check current server status
        var status = await GetStatusAsync(http, baseUrl, ct);
        if (!string.IsNullOrEmpty(status.InviteUrl))
        {
            // A meeting is already active on this server — return it directly so user can join immediately.
            return status;
        }

        // 2. Ensure public address is configured on server if empty
        if (string.IsNullOrEmpty(status.Address))
        {
            using var addrResp = await http.PostAsync($"{baseUrl}/address?address={Uri.EscapeDataString(addr)}", null, ct);
            if (!addrResp.IsSuccessStatusCode)
            {
                var err = (await addrResp.Content.ReadAsStringAsync(ct)).Trim();
                throw new InvalidOperationException(string.IsNullOrEmpty(err) ? $"保存服务器地址失败 ({(int)addrResp.StatusCode})" : err);
            }
        }

        // 3. Start meeting
        using var startResp = await http.PostAsync($"{baseUrl}/start?title={Uri.EscapeDataString(topic)}", null, ct);
        if (!startResp.IsSuccessStatusCode)
        {
            var err = (await startResp.Content.ReadAsStringAsync(ct)).Trim();
            throw new InvalidOperationException(string.IsNullOrEmpty(err) ? $"开启会议失败 ({(int)startResp.StatusCode})" : err);
        }

        var json = await startResp.Content.ReadAsStringAsync(ct);
        return ParseResult(json);
    }

    public static async Task EndMeetingAsync(string serverAddress, string adminKey, string meetingId, CancellationToken ct = default)
    {
        var addr = NormalizeAddress(serverAddress);
        if (string.IsNullOrEmpty(addr) || string.IsNullOrEmpty(adminKey) || string.IsNullOrEmpty(meetingId)) return;
        using var http = CreateAdminClient(adminKey.Trim());
        using var resp = await http.PostAsync($"https://{addr}/end?id={Uri.EscapeDataString(meetingId)}", null, ct);
        if (!resp.IsSuccessStatusCode)
        {
            var err = (await resp.Content.ReadAsStringAsync(ct)).Trim();
            throw new InvalidOperationException(string.IsNullOrEmpty(err) ? $"结束会议失败 ({(int)resp.StatusCode})" : err);
        }
    }

    private static async Task<HostedMeetingResult> GetStatusAsync(HttpClient http, string baseUrl, CancellationToken ct)
    {
        using var resp = await http.GetAsync($"{baseUrl}/status", ct);
        if (!resp.IsSuccessStatusCode)
        {
            var err = (await resp.Content.ReadAsStringAsync(ct)).Trim();
            throw new InvalidOperationException(string.IsNullOrEmpty(err) ? $"连接服务器失败 ({(int)resp.StatusCode})" : err);
        }
        var json = await resp.Content.ReadAsStringAsync(ct);
        return ParseResult(json);
    }

    private static HostedMeetingResult ParseResult(string json)
    {
        var obj = JsonNode.Parse(json)?.AsObject() ?? throw new InvalidOperationException("服务器返回格式异常");
        return new HostedMeetingResult(
            obj["url"]?.GetValue<string>() ?? "",
            obj["title"]?.GetValue<string>() ?? "",
            obj["address"]?.GetValue<string>() ?? "",
            obj["id"]?.GetValue<string>() ?? "",
            obj["qr"]?.GetValue<string>());
    }

    private static string NormalizeAddress(string raw)
    {
        var s = raw.Trim();
        if (s.StartsWith("https://", StringComparison.OrdinalIgnoreCase)) s = s[8..];
        else if (s.StartsWith("http://", StringComparison.OrdinalIgnoreCase)) s = s[7..];
        s = s.TrimEnd('/');
        if (!s.Contains(':')) s += ":8443";
        return s;
    }

    private static HttpClient CreateAdminClient(string adminKey)
    {
        // Self-hosted RunMeet servers use self-signed ECDSA TLS certificates by default.
        var handler = new HttpClientHandler
        {
            ServerCertificateCustomValidationCallback = HttpClientHandler.DangerousAcceptAnyServerCertificateValidator
        };
        var http = new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(15) };
        http.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Bearer", adminKey);
        return http;
    }
}
