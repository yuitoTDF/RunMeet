using System.Diagnostics;
using System.Runtime.InteropServices.WindowsRuntime;
using RunMeet.Windows.Models;
using Windows.Devices.Enumeration;
using Windows.Graphics.Imaging;
using Windows.Media.Capture;
using Windows.Media.Capture.Frames;
using Windows.Media.MediaProperties;

namespace RunMeet.Windows.Services;

public sealed record CameraDeviceItem(string Id, string Name, bool IsVirtual);
public sealed record AudioDeviceItem(int Index, string Name);

/// <summary>
/// Native WinRT MediaCapture + MediaFrameReader camera service.
/// Lists both physical and virtual cameras (OBS, Share-Camera, etc.) for user selection,
/// while preferring real RGB webcams as the automatic default.
/// </summary>
public sealed class CameraCaptureService : IAsyncDisposable
{
    private MediaCapture? _capture;
    private MediaFrameReader? _reader;
    private readonly SemaphoreSlim _gate = new(1, 1);
    private volatile bool _running;

    public bool IsRunning => _running;
    public string? ActiveDeviceId { get; private set; }
    public event Action<VideoFrameData>? FrameCaptured;

    public static async Task<List<CameraDeviceItem>> GetDevicesAsync()
    {
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var result = new List<CameraDeviceItem>();

        // 1. Frame source groups (physical + virtual WinRT frame sources)
        try
        {
            var groups = await MediaFrameSourceGroup.FindAllAsync();
            foreach (var g in groups)
            {
                var hasVideo = g.SourceInfos.Any(s =>
                    s.MediaStreamType is MediaStreamType.VideoPreview or MediaStreamType.VideoRecord &&
                    s.SourceKind is MediaFrameSourceKind.Color or MediaFrameSourceKind.Custom);
                if (!hasVideo) continue;
                var name = string.IsNullOrWhiteSpace(g.DisplayName) ? "摄像头" : g.DisplayName.Trim();
                if (IsIrCamera(name)) continue;
                if (seen.Add(g.Id))
                    result.Add(new CameraDeviceItem(g.Id, name, IsVirtualCamera(name)));
            }
        }
        catch { }

        // 2. Also include any VideoCapture devices (e.g., DirectShow / virtual cameras)
        try
        {
            var devices = await DeviceInformation.FindAllAsync(DeviceClass.VideoCapture);
            foreach (var d in devices)
            {
                var name = string.IsNullOrWhiteSpace(d.Name) ? "摄像头" : d.Name.Trim();
                if (IsIrCamera(name)) continue;
                if (result.Any(x => x.Name.Equals(name, StringComparison.OrdinalIgnoreCase))) continue;
                if (seen.Add(d.Id))
                    result.Add(new CameraDeviceItem(d.Id, name, IsVirtualCamera(name)));
            }
        }
        catch { }

        // Physical RGB cameras first, virtual cameras listed right after.
        result.Sort((a, b) => a.IsVirtual.CompareTo(b.IsVirtual));
        return result;
    }

    private static bool IsIrCamera(string name)
    {
        var lower = name.ToLowerInvariant();
        return lower.Contains("ir camera") || lower.Contains("infrared") || lower.EndsWith(" ir");
    }

    private static bool IsVirtualCamera(string name)
    {
        var lower = name.ToLowerInvariant();
        return lower.Contains("virtual") || lower.Contains("obs") || lower.Contains("share-") ||
               lower.Contains("ndi") || lower.Contains("snap") || lower.Contains("droidcam") || lower.Contains("iriun");
    }

    public async Task StartAsync(string? preferredDeviceId = null)
    {
        await _gate.WaitAsync();
        try
        {
            await StopInternalAsync();

            var candidates = await GetDevicesAsync();
            if (candidates.Count == 0)
                throw new InvalidOperationException("未检测到可用的摄像头设备，请在 Windows 隐私设置中允许应用访问摄像头。");

            var ordered = candidates
                .OrderBy(c => c.Id == preferredDeviceId ? 0 : 1)
                .ThenBy(c => c.IsVirtual ? 1 : 0)
                .ToList();

            var groups = await MediaFrameSourceGroup.FindAllAsync();
            Exception? lastError = null;

            foreach (var dev in ordered)
            {
                try
                {
                    var group = groups.FirstOrDefault(g =>
                        g.Id.Equals(dev.Id, StringComparison.OrdinalIgnoreCase) ||
                        g.DisplayName.Equals(dev.Name, StringComparison.OrdinalIgnoreCase));

                    var capture = new MediaCapture();
                    var settings = new MediaCaptureInitializationSettings
                    {
                        SharingMode = MediaCaptureSharingMode.SharedReadOnly,
                        MemoryPreference = MediaCaptureMemoryPreference.Cpu,
                        StreamingCaptureMode = StreamingCaptureMode.Video
                    };
                    if (group is not null) settings.SourceGroup = group;
                    else settings.VideoDeviceId = dev.Id;

                    try
                    {
                        await capture.InitializeAsync(settings);
                    }
                    catch
                    {
                        capture.Dispose();
                        capture = new MediaCapture();
                        settings.SharingMode = MediaCaptureSharingMode.ExclusiveControl;
                        await capture.InitializeAsync(settings);
                    }

                    var source = capture.FrameSources.Values.FirstOrDefault(s =>
                        s.Info.SourceKind == MediaFrameSourceKind.Color &&
                        s.Info.MediaStreamType is MediaStreamType.VideoPreview or MediaStreamType.VideoRecord)
                        ?? capture.FrameSources.Values.FirstOrDefault();

                    if (source is null)
                    {
                        capture.Dispose();
                        continue;
                    }

                    var bestFormat = source.SupportedFormats
                        .Where(f => f.VideoFormat.Width > 0 && f.VideoFormat.Height > 0 && f.VideoFormat.Width <= 1280)
                        .OrderByDescending(f => f.VideoFormat.Width * f.VideoFormat.Height)
                        .ThenByDescending(f => f.FrameRate.Denominator > 0 ? (double)f.FrameRate.Numerator / f.FrameRate.Denominator : 0)
                        .FirstOrDefault();
                    if (bestFormat is not null)
                    {
                        try { await source.SetFormatAsync(bestFormat); } catch { }
                    }

                    var reader = await capture.CreateFrameReaderAsync(source, MediaEncodingSubtypes.Bgra8);
                    reader.AcquisitionMode = MediaFrameReaderAcquisitionMode.Realtime;
                    reader.FrameArrived += OnFrameArrived;

                    var status = await reader.StartAsync();
                    if (status != MediaFrameReaderStartStatus.Success)
                    {
                        reader.FrameArrived -= OnFrameArrived;
                        reader.Dispose();
                        capture.Dispose();
                        throw new InvalidOperationException($"启动摄像头采集失败（{status}）");
                    }

                    _capture = capture;
                    _reader = reader;
                    ActiveDeviceId = dev.Id;
                    _running = true;
                    return;
                }
                catch (Exception ex)
                {
                    lastError = ex;
                    // If the user explicitly selected a specific device, don't silently swallow its error
                    // unless another camera succeeds — keep trying fallback only when preferredDeviceId is null.
                    if (preferredDeviceId is not null && dev.Id == preferredDeviceId)
                        throw new InvalidOperationException($"无法打开所选摄像头「{dev.Name}」：{ex.Message}", ex);
                }
            }

            throw new InvalidOperationException($"无法打开摄像头：{lastError?.Message ?? "设备被占用或权限受限"}");
        }
        finally
        {
            _gate.Release();
        }
    }

    private void OnFrameArrived(MediaFrameReader sender, MediaFrameArrivedEventArgs args)
    {
        if (!_running) return;
        using var frame = sender.TryAcquireLatestFrame();
        var vmf = frame?.VideoMediaFrame;
        if (vmf?.SoftwareBitmap is null) return;

        SoftwareBitmap? converted = null;
        try
        {
            var bmp = vmf.SoftwareBitmap;
            if (bmp.BitmapPixelFormat != BitmapPixelFormat.Bgra8 || bmp.BitmapAlphaMode != BitmapAlphaMode.Premultiplied)
            {
                converted = SoftwareBitmap.Convert(bmp, BitmapPixelFormat.Bgra8, BitmapAlphaMode.Premultiplied);
                bmp = converted;
            }

            var w = bmp.PixelWidth;
            var h = bmp.PixelHeight;
            if (w <= 0 || h <= 0) return;

            var bytes = new byte[w * h * 4];
            bmp.CopyToBuffer(bytes.AsBuffer());
            FrameCaptured?.Invoke(new VideoFrameData(w, h, bytes, Stopwatch.GetTimestamp()));
        }
        catch { }
        finally
        {
            converted?.Dispose();
        }
    }

    public async Task StopAsync()
    {
        await _gate.WaitAsync();
        try { await StopInternalAsync(); }
        finally { _gate.Release(); }
    }

    private async Task StopInternalAsync()
    {
        _running = false;
        if (_reader is not null)
        {
            var r = _reader;
            _reader = null;
            r.FrameArrived -= OnFrameArrived;
            try { await r.StopAsync(); } catch { }
            r.Dispose();
        }
        if (_capture is not null)
        {
            var c = _capture;
            _capture = null;
            c.Dispose();
        }
    }

    public async ValueTask DisposeAsync()
    {
        await StopAsync();
        _gate.Dispose();
    }
}
