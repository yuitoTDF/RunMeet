using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using RunMeet.Windows.Models;

namespace RunMeet.Windows.Services;

/// <summary>
/// Native Windows monitor &amp; window enumerator and frame capturer with static-frame suppression
/// and per-viewer even-aligned ROI cropping (parity with clients/windows Screen.kt).
/// </summary>
public sealed class DesktopCaptureService : IDisposable
{
    private CancellationTokenSource? _cts;
    private Task? _loopTask;
    private ShareQuality _quality = ShareQuality.Document;
    private DesktopSourceItem? _activeSource;
    private byte[]? _previousHash;
    private long _previousGeometry;
    private long _lastEmitTicks;

    public bool IsActive { get; private set; }
    public ShareQuality Quality => _quality;
    public event Action<VideoFrameData, bool>? FrameCaptured;

    public static List<DesktopSourceItem> EnumerateSources(bool windowMode)
    {
        return windowMode ? EnumerateWindows() : EnumerateMonitors();
    }

    public void SetQuality(ShareQuality quality) => _quality = quality;

    public void Start(DesktopSourceItem source, ShareQuality quality)
    {
        Stop();
        _activeSource = source;
        _quality = quality;
        _previousHash = null;
        _previousGeometry = 0;
        _lastEmitTicks = 0;
        _cts = new CancellationTokenSource();
        IsActive = true;
        _loopTask = Task.Run(() => CaptureLoopAsync(source, _cts.Token));
    }

    public void Stop()
    {
        IsActive = false;
        _cts?.Cancel();
        try { _loopTask?.Wait(500); } catch { }
        _cts?.Dispose();
        _cts = null;
        _loopTask = null;
        _activeSource = null;
        _previousHash = null;
    }

    private async Task CaptureLoopAsync(DesktopSourceItem source, CancellationToken ct)
    {
        var sw = Stopwatch.StartNew();
        while (!ct.IsCancellationRequested)
        {
            var frameStart = sw.ElapsedMilliseconds;
            try
            {
                var captured = source.IsWindow
                    ? CaptureWindow(source.Handle)
                    : CaptureMonitor(source);

                if (captured is not null)
                {
                    var now = Stopwatch.GetTimestamp();
                    var geometry = ((long)captured.Width << 32) | (uint)captured.Height;
                    var hash = SHA256.HashData(captured.BgraPixels);
                    var dirty = geometry != _previousGeometry || _previousHash is null || !hash.AsSpan().SequenceEqual(_previousHash);
                    _previousGeometry = geometry;
                    _previousHash = hash;

                    var elapsedSeconds = (now - _lastEmitTicks) / (double)Stopwatch.Frequency;
                    if (dirty || _lastEmitTicks == 0 || elapsedSeconds >= 2.0)
                    {
                        _lastEmitTicks = now;
                        FrameCaptured?.Invoke(captured, dirty);
                    }
                }
            }
            catch { }

            var targetMs = Math.Max(16, 1000 / Math.Max(1, _quality.Fps()));
            var sleepMs = (int)Math.Max(5, targetMs - (sw.ElapsedMilliseconds - frameStart));
            try { await Task.Delay(sleepMs, ct); } catch (OperationCanceledException) { break; }
        }
    }

    public static VideoFrameData? CropBgra(VideoFrameData frame, CropRegion? region)
    {
        if (region is null) return DownscaleIfNeeded(frame, 1920, 1080);
        static int Even(double n) => ((int)n) & ~1;

        var x = Even(region.X * frame.Width);
        var y = Even(region.Y * frame.Height);
        var w = Even(region.W * frame.Width);
        var h = Even(region.H * frame.Height);
        if (w <= 0 || h <= 0) return null;
        if (x + w > frame.Width) w = Even(frame.Width - x);
        if (y + h > frame.Height) h = Even(frame.Height - y);
        if (w <= 0 || h <= 0) return null;

        var dst = new byte[w * h * 4];
        var srcStride = frame.Width * 4;
        var dstStride = w * 4;
        for (int row = 0; row < h; row++)
        {
            Buffer.BlockCopy(frame.BgraPixels, (y + row) * srcStride + x * 4, dst, row * dstStride, dstStride);
        }
        return DownscaleIfNeeded(new VideoFrameData(w, h, dst, frame.TimestampTicks), 1920, 1080);
    }

    public static VideoFrameData DownscaleIfNeeded(VideoFrameData frame, int maxW, int maxH)
    {
        if (frame.Width <= maxW && frame.Height <= maxH) return frame;
        var scale = Math.Min((double)maxW / frame.Width, (double)maxH / frame.Height);
        var nw = Math.Max(2, ((int)(frame.Width * scale)) & ~1);
        var nh = Math.Max(2, ((int)(frame.Height * scale)) & ~1);
        var dst = new byte[nw * nh * 4];
        var src = frame.BgraPixels;
        int sw = frame.Width, sh = frame.Height;
        for (int y = 0; y < nh; y++)
        {
            int sy = (int)((long)y * sh / nh);
            int srcRow = sy * sw * 4;
            int dstRow = y * nw * 4;
            for (int x = 0; x < nw; x++)
            {
                int sx = (int)((long)x * sw / nw);
                int si = srcRow + sx * 4;
                int di = dstRow + x * 4;
                dst[di] = src[si];
                dst[di + 1] = src[si + 1];
                dst[di + 2] = src[si + 2];
                dst[di + 3] = 255;
            }
        }
        return new VideoFrameData(nw, nh, dst, frame.TimestampTicks);
    }

    private static VideoFrameData? CaptureMonitor(DesktopSourceItem monitor)
    {
        if (monitor.Width <= 0 || monitor.Height <= 0) return null;
        var w = monitor.Width & ~1;
        var h = monitor.Height & ~1;
        if (w <= 0 || h <= 0) return null;

        nint hdcScreen = GetDC(nint.Zero);
        if (hdcScreen == nint.Zero) return null;
        try
        {
            return CaptureFromDc(hdcScreen, monitor.Left, monitor.Top, w, h, nint.Zero);
        }
        finally
        {
            ReleaseDC(nint.Zero, hdcScreen);
        }
    }

    private static VideoFrameData? CaptureWindow(nint hwnd)
    {
        if (!IsWindow(hwnd) || !GetWindowRect(hwnd, out var rect)) return null;
        var w = (rect.Right - rect.Left) & ~1;
        var h = (rect.Bottom - rect.Top) & ~1;
        if (w <= 0 || h <= 0) return null;

        nint hdcScreen = GetDC(nint.Zero);
        if (hdcScreen == nint.Zero) return null;
        try
        {
            return CaptureFromDc(hdcScreen, rect.Left, rect.Top, w, h, hwnd);
        }
        finally
        {
            ReleaseDC(nint.Zero, hdcScreen);
        }
    }

    private static VideoFrameData? CaptureFromDc(nint hdcSrc, int srcX, int srcY, int width, int height, nint windowHwnd)
    {
        nint hdcMem = CreateCompatibleDC(hdcSrc);
        if (hdcMem == nint.Zero) return null;
        nint hBitmap = CreateCompatibleBitmap(hdcSrc, width, height);
        if (hBitmap == nint.Zero) { DeleteDC(hdcMem); return null; }

        nint oldObj = SelectObject(hdcMem, hBitmap);
        try
        {
            bool ok = false;
            if (windowHwnd != nint.Zero)
            {
                ok = PrintWindow(windowHwnd, hdcMem, PW_RENDERFULLCONTENT);
            }
            if (!ok)
            {
                ok = BitBlt(hdcMem, 0, 0, width, height, hdcSrc, srcX, srcY, SRCCOPY | CAPTUREBLT);
            }
            if (!ok) return null;

            var bmi = new BITMAPINFO
            {
                bmiHeader = new BITMAPINFOHEADER
                {
                    biSize = (uint)Marshal.SizeOf<BITMAPINFOHEADER>(),
                    biWidth = width,
                    biHeight = -height, // top-down BGRA
                    biPlanes = 1,
                    biBitCount = 32,
                    biCompression = BI_RGB
                }
            };

            var pixels = new byte[width * height * 4];
            var lines = GetDIBits(hdcMem, hBitmap, 0, (uint)height, pixels, ref bmi, DIB_RGB_COLORS);
            if (lines == 0) return null;
            return new VideoFrameData(width, height, pixels, Stopwatch.GetTimestamp());
        }
        finally
        {
            SelectObject(hdcMem, oldObj);
            DeleteObject(hBitmap);
            DeleteDC(hdcMem);
        }
    }

    private static List<DesktopSourceItem> EnumerateMonitors()
    {
        var list = new List<DesktopSourceItem>();
        int idx = 0;
        EnumDisplayMonitors(nint.Zero, nint.Zero, (hMonitor, _, _, _) =>
        {
            var info = new MONITORINFOEX { cbSize = Marshal.SizeOf<MONITORINFOEX>() };
            if (GetMonitorInfo(hMonitor, ref info))
            {
                idx++;
                var r = info.rcMonitor;
                var w = r.Right - r.Left;
                var h = r.Bottom - r.Top;
                var primary = (info.dwFlags & 1) != 0 ? "（主显示器）" : "";
                var title = $"显示器 {idx}{primary} · {w}×{h}";
                list.Add(new DesktopSourceItem(idx, title, false, hMonitor, r.Left, r.Top, w, h));
            }
            return true;
        }, nint.Zero);
        return list;
    }

    private static List<DesktopSourceItem> EnumerateWindows()
    {
        var list = new List<DesktopSourceItem>();
        var selfPid = Environment.ProcessId;
        int idx = 0;
        EnumWindows((hwnd, _) =>
        {
            if (!IsWindowVisible(hwnd) || IsIconic(hwnd)) return true;
            if (GetWindowLongPtr(hwnd, GWL_EXSTYLE).ToInt64() is long ex && (ex & WS_EX_TOOLWINDOW) != 0) return true;
            if (DwmGetWindowAttribute(hwnd, DWMWA_CLOAKED, out int cloaked, sizeof(int)) == 0 && cloaked != 0) return true;
            GetWindowThreadProcessId(hwnd, out uint pid);
            if (pid == selfPid) return true;

            int len = GetWindowTextLength(hwnd);
            if (len <= 0) return true;
            var sb = new StringBuilder(len + 1);
            GetWindowText(hwnd, sb, sb.Capacity);
            var title = sb.ToString().Trim();
            if (string.IsNullOrEmpty(title)) return true;

            if (!GetWindowRect(hwnd, out var rect)) return true;
            var w = rect.Right - rect.Left;
            var h = rect.Bottom - rect.Top;
            if (w < 64 || h < 64) return true;

            idx++;
            list.Add(new DesktopSourceItem(hwnd.ToInt64(), title, true, hwnd, rect.Left, rect.Top, w, h));
            return true;
        }, nint.Zero);
        return list;
    }

    public void Dispose() => Stop();

    private const int GWL_EXSTYLE = -20;
    private const long WS_EX_TOOLWINDOW = 0x00000080L;
    private const int DWMWA_CLOAKED = 14;
    private const uint PW_RENDERFULLCONTENT = 2;
    private const int SRCCOPY = 0x00CC0020;
    private const int CAPTUREBLT = 0x40000000;
    private const uint BI_RGB = 0;
    private const uint DIB_RGB_COLORS = 0;

    private delegate bool MonitorEnumProc(nint hMonitor, nint hdcMonitor, nint lprcMonitor, nint dwData);
    private delegate bool EnumWindowsProc(nint hWnd, nint lParam);

    [StructLayout(LayoutKind.Sequential)]
    private struct RECT { public int Left, Top, Right, Bottom; }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct MONITORINFOEX
    {
        public int cbSize;
        public RECT rcMonitor;
        public RECT rcWork;
        public uint dwFlags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)]
        public string szDevice;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct BITMAPINFOHEADER
    {
        public uint biSize;
        public int biWidth;
        public int biHeight;
        public ushort biPlanes;
        public ushort biBitCount;
        public uint biCompression;
        public uint biSizeImage;
        public int biXPelsPerMeter;
        public int biYPelsPerMeter;
        public uint biClrUsed;
        public uint biClrImportant;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct BITMAPINFO
    {
        public BITMAPINFOHEADER bmiHeader;
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 1)]
        public uint[] bmiColors;
    }

    [DllImport("user32.dll")] private static extern bool EnumDisplayMonitors(nint hdc, nint lprcClip, MonitorEnumProc lpfnEnum, nint dwData);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern bool GetMonitorInfo(nint hMonitor, ref MONITORINFOEX lpmi);
    [DllImport("user32.dll")] private static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, nint lParam);
    [DllImport("user32.dll")] private static extern bool IsWindow(nint hWnd);
    [DllImport("user32.dll")] private static extern bool IsWindowVisible(nint hWnd);
    [DllImport("user32.dll")] private static extern bool IsIconic(nint hWnd);
    [DllImport("user32.dll")] private static extern nint GetWindowLongPtr(nint hWnd, int nIndex);
    [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(nint hWnd, out uint lpdwProcessId);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern int GetWindowTextLength(nint hWnd);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern int GetWindowText(nint hWnd, StringBuilder lpString, int nMaxCount);
    [DllImport("user32.dll")] private static extern bool GetWindowRect(nint hWnd, out RECT lpRect);
    [DllImport("user32.dll")] private static extern nint GetDC(nint hWnd);
    [DllImport("user32.dll")] private static extern int ReleaseDC(nint hWnd, nint hDC);
    [DllImport("user32.dll")] private static extern bool PrintWindow(nint hwnd, nint hdcBlt, uint nFlags);
    [DllImport("gdi32.dll")] private static extern nint CreateCompatibleDC(nint hdc);
    [DllImport("gdi32.dll")] private static extern bool DeleteDC(nint hdc);
    [DllImport("gdi32.dll")] private static extern nint CreateCompatibleBitmap(nint hdc, int cx, int cy);
    [DllImport("gdi32.dll")] private static extern nint SelectObject(nint hdc, nint h);
    [DllImport("gdi32.dll")] private static extern bool DeleteObject(nint ho);
    [DllImport("gdi32.dll")] private static extern bool BitBlt(nint hdc, int x, int y, int cx, int cy, nint hdcSrc, int x1, int y1, int rop);
    [DllImport("gdi32.dll")] private static extern int GetDIBits(nint hdc, nint hbm, uint start, uint cLines, [Out] byte[] lpvBits, ref BITMAPINFO lpbmi, uint usage);
    [DllImport("dwmapi.dll")] private static extern int DwmGetWindowAttribute(nint hwnd, int dwAttribute, out int pvAttribute, int cbAttribute);
}
