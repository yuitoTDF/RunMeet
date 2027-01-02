using System.Net;
using System.Net.Sockets;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;

namespace RunMeet.Windows.Models;

public sealed record Invitation(string Host, int Port, string Token, string Pin, string Raw)
{
    public string Address => $"{Host}:{Port}";
    public Uri WebSocketUri => new($"wss://{Host}:{Port}/join");
}

public static partial class InviteParser
{
    [GeneratedRegex(@"^runmeet://(?<host>[0-9.]+):(?<port>[0-9]{1,5})/(?<token>[A-Za-z0-9_-]{32})#(?<pin>[0-9a-fA-F]{64})$", RegexOptions.Compiled)]
    private static partial Regex Pattern();

    public static bool TryParse(string? raw, out Invitation invitation)
    {
        invitation = null!;
        if (string.IsNullOrWhiteSpace(raw)) return false;
        var trimmed = raw.Trim();
        var normalized = trimmed.StartsWith("https://runmeet.stream/#", StringComparison.OrdinalIgnoreCase)
            ? trimmed["https://runmeet.stream/#".Length..]
            : trimmed;

        var match = Pattern().Match(normalized);
        if (!match.Success) return false;

        var host = match.Groups["host"].Value;
        var parts = host.Split('.');
        if (parts.Length != 4) return false;
        foreach (var part in parts)
        {
            if (!int.TryParse(part, out var octet) || octet < 0 || octet > 255 || octet.ToString() != part)
                return false;
        }
        if (!IPAddress.TryParse(host, out var ip) || ip.AddressFamily != AddressFamily.InterNetwork) return false;
        if (!int.TryParse(match.Groups["port"].Value, out var port) || port is < 1 or > 65535) return false;

        var token = match.Groups["token"].Value;
        var pin = match.Groups["pin"].Value.ToLowerInvariant();
        invitation = new Invitation(host, port, token, pin, $"runmeet://{host}:{port}/{token}#{pin}");
        return true;
    }

    public static string? GetAddress(string? raw) => TryParse(raw, out var inv) ? inv.Address : null;
}

public enum ShareQuality
{
    Document,
    Motion,
    Low
}

public static class ShareQualityExtensions
{
    public static string Label(this ShareQuality q) => q switch
    {
        ShareQuality.Document => "文字清晰",
        ShareQuality.Motion => "动态流畅",
        ShareQuality.Low => "节省流量",
        _ => "文字清晰"
    };

    public static int Fps(this ShareQuality q) => q switch
    {
        ShareQuality.Document => 12,
        ShareQuality.Motion => 30,
        ShareQuality.Low => 8,
        _ => 12
    };

    public static int MaxBitrateBps(this ShareQuality q) => q switch
    {
        ShareQuality.Document => 4_000_000,
        ShareQuality.Motion => 6_000_000,
        ShareQuality.Low => 1_000_000,
        _ => 4_000_000
    };
}

public sealed record DesktopSourceItem(long Id, string Title, bool IsWindow, nint Handle, int Left, int Top, int Width, int Height);

public sealed record ChatMessageModel(string? Sender, string Text, DateTimeOffset Timestamp)
{
    public bool IsMine => Sender is null;
    public string DisplaySender => Sender ?? "我";
}

public enum RoomLayoutMode
{
    Focus,
    Grid,
    Split
}

public enum DrawerKind
{
    None,
    People,
    Chat
}

public sealed record VideoFrameData(int Width, int Height, byte[] BgraPixels, long TimestampTicks);

public sealed record CropRegion(double X, double Y, double W, double H)
{
    public static bool TryParse(JsonNode? node, out CropRegion? region)
    {
        region = null;
        if (node is null) return true;
        if (node is not JsonArray arr || arr.Count != 4) return false;
        var vals = new double[4];
        for (int i = 0; i < 4; i++)
        {
            if (arr[i] is null || !arr[i]!.AsValue().TryGetValue<double>(out vals[i])) return false;
            if (double.IsNaN(vals[i]) || vals[i] < 0.0 || vals[i] > 1.0) return false;
        }
        if (vals[2] < 0.05 || vals[3] < 0.05 || vals[0] + vals[2] > 1.000001 || vals[1] + vals[3] > 1.000001)
            return false;
        region = new CropRegion(vals[0], vals[1], vals[2], vals[3]);
        return true;
    }
}

/// <summary>
/// Coordinates always refer to the original desktop, never to a previous crop.
/// Direct port of clients/shared/ShareZoom.kt.
/// </summary>
public readonly record struct Viewport(float Left = 0f, float Top = 0f, float Scale = 1f)
{
    public Viewport Move(float x, float y, float dx, float dy, float factor)
    {
        var curScale = Scale;
        var next = Math.Clamp(curScale * factor, 1f, 8f);
        if (next <= 1.001f) return new Viewport(0f, 0f, 1f);
        var limit = 1f - 1f / next;
        float Origin(float start, float focus, float pan) =>
            Math.Clamp(start + focus / curScale - (focus + pan) / next, 0f, limit);
        return new Viewport(Origin(Left, x, dx), Origin(Top, y, dy), next);
    }

    public JsonObject ToRoiMessage()
    {
        var obj = new JsonObject();
        if (Scale <= 1.001f)
        {
            obj["roi"] = null;
        }
        else
        {
            var side = 1.0 / Scale;
            obj["roi"] = new JsonArray((double)Left, (double)Top, side, side);
        }
        return obj;
    }
}
