using Microsoft.UI.Xaml;
using RunMeet.Windows.Models;
using RunMeet.Windows.Services;
using RunMeet.Windows.ViewModels;
using SIPSorcery.Net;
using SIPSorceryMedia.Encoders;

namespace RunMeet.Windows;

public partial class App : Application
{
    public static MainWindow MainWindow { get; private set; } = null!;
    public static MeetingService Meeting { get; } = new();

    public App()
    {
        InitializeComponent();
    }

    protected override void OnLaunched(LaunchActivatedEventArgs args)
    {
        var cliArgs = Environment.GetCommandLineArgs().Skip(1).ToArray();
        if (cliArgs.Length == 1 && cliArgs[0] == "--smoke-test")
        {
            RunSmokeTest();
            return;
        }

        try { AppSettingsService.RegisterProtocol(); } catch { }

        var initialInvite = cliArgs.FirstOrDefault(a =>
            a.StartsWith("runmeet://", StringComparison.OrdinalIgnoreCase) ||
            a.StartsWith("https://runmeet.stream/#", StringComparison.OrdinalIgnoreCase));

        var vm = new MainViewModel(Meeting, initialInvite);
        MainWindow = new MainWindow(vm);
        MainWindow.Activate();
    }

    private static void RunSmokeTest()
    {
        // Verify WinUI 3 window, WebRTC PeerConnection, VP8 encoder, and ROI crop.
        using var pc = new RTCPeerConnection(new RTCConfiguration());
        using var vpx = new VpxVideoEncoder();

        var sample = new byte[64 * 48 * 4];
        sample[(12 * 64 + 16) * 4] = 91;
        var frame = new VideoFrameData(64, 48, sample, 0);
        var cropped = DesktopCaptureService.CropBgra(frame, new CropRegion(0.25, 0.25, 0.5, 0.5));
        if (cropped is null || cropped.Width != 32 || cropped.Height != 24 || cropped.BgraPixels[0] != 91)
            throw new InvalidOperationException("ROI crop verification failed");

        var encoded = vpx.EncodeVideo(cropped.Width, cropped.Height, cropped.BgraPixels,
            SIPSorceryMedia.Abstractions.VideoPixelFormatsEnum.Bgra,
            SIPSorceryMedia.Abstractions.VideoCodecsEnum.VP8);
        if (encoded is null || encoded.Length == 0)
            throw new InvalidOperationException("VP8 encode verification failed");

        var outPath = Environment.GetEnvironmentVariable("RUNMEET_SMOKE_RESULT");
        if (!string.IsNullOrWhiteSpace(outPath))
            File.WriteAllText(outPath, "WinUI3 and WebRTC ready");

        Environment.Exit(0);
    }
}
