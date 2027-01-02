using System.Runtime.InteropServices;
using Microsoft.UI;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using WinColor = global::Windows.UI.Color;
using WinPoint = global::Windows.Foundation.Point;
using RunMeet.Windows.Controls;
using RunMeet.Windows.Models;
using RunMeet.Windows.Services;
using RunMeet.Windows.ViewModels;
using Windows.ApplicationModel.DataTransfer;
using Windows.Graphics;
using Windows.Storage.Pickers;
using Windows.System;
using WinRT.Interop;

namespace RunMeet.Windows;

public sealed partial class MainWindow : Window
{
    public MainViewModel ViewModel { get; }

    private AppWindow? _appWindow;
    private readonly DispatcherTimer _durationTimer = new() { Interval = TimeSpan.FromSeconds(1) };
    private readonly Dictionary<string, VideoSurface> _surfaces = new();
    private List<CameraDeviceItem> _cameras = new();
    private List<AudioDeviceItem> _mics = new();
    private bool _suppressDeviceSelection;
    private DateTimeOffset _meetingStartedAt;
    private bool _wasInMeeting;
    private string _stageSignature = "";
    private UpdateInfo? _availableUpdate;
    private bool _inviteCopiedFeedback;

    // Teams (Fluent 2) palette
    private static readonly WinColor BrandColor = WinColor.FromArgb(255, 0x5B, 0x5F, 0xC7);
    private static readonly WinColor BrandHoverColor = WinColor.FromArgb(255, 0x7B, 0x83, 0xEB);
    private static readonly WinColor SuccessColor = WinColor.FromArgb(255, 0x4C, 0xC3, 0x8A);
    private static readonly WinColor DangerColor = WinColor.FromArgb(255, 0xD1, 0x34, 0x38);

    private static readonly WinColor[] TileTones =
    [
        WinColor.FromArgb(255, 0x2F, 0x2F, 0x48),
        WinColor.FromArgb(255, 0x23, 0x3D, 0x44),
        WinColor.FromArgb(255, 0x47, 0x32, 0x34),
        WinColor.FromArgb(255, 0x42, 0x2D, 0x42),
        WinColor.FromArgb(255, 0x27, 0x39, 0x56),
        WinColor.FromArgb(255, 0x35, 0x3E, 0x2B)
    ];

    private static readonly WinColor[] AvatarColors =
    [
        WinColor.FromArgb(255, 0xC2, 0xB9, 0xFF),
        WinColor.FromArgb(255, 0x93, 0xDC, 0xD6),
        WinColor.FromArgb(255, 0xFF, 0xC4, 0x98),
        WinColor.FromArgb(255, 0xED, 0xAC, 0xCD),
        WinColor.FromArgb(255, 0xA0, 0xC7, 0xFF),
        WinColor.FromArgb(255, 0xD1, 0xDF, 0x8C)
    ];

    public MainWindow(MainViewModel viewModel)
    {
        ViewModel = viewModel;
        InitializeComponent();

        ConfigureWindow();
        ApplyTheme();
        VersionLabelText.Text = $"{UpdateService.CurrentVersionDisplay} · 检查更新";
        HostAdminKeyBox.Password = ViewModel.HostAdminKey;

        PeopleDrawerList.ItemsSource = ViewModel.Participants;
        ChatListView.ItemsSource = ViewModel.Messages;

        _durationTimer.Tick += (_, _) =>
        {
            var elapsed = DateTimeOffset.Now - _meetingStartedAt;
            DurationText.Text = $"{(int)elapsed.TotalMinutes:D2}:{elapsed.Seconds:D2}";
        };

        ViewModel.Meeting.StateChanged += (_, _) => DispatcherQueue.TryEnqueue(SyncUi);
        ViewModel.Meeting.LocalVideoFrameReceived += frame => DispatcherQueue.TryEnqueue(() => OnLocalFrame(frame));
        ViewModel.Meeting.LocalScreenFrameReceived += frame => DispatcherQueue.TryEnqueue(() => OnLocalScreenFrame(frame));
        ViewModel.Meeting.RemoteVideoFrameReceived += (peerId, frame) => DispatcherQueue.TryEnqueue(() => OnRemoteFrame(peerId, frame));
        ViewModel.Meeting.HostControlRequested += (action, fromName) => DispatcherQueue.TryEnqueue(() => HandleHostControl(action, fromName));

        Closed += async (_, _) =>
        {
            _durationTimer.Stop();
            await ViewModel.Meeting.DisposeAsync();
        };

        _ = LoadDevicesAsync();
        _ = CheckUpdateSilentlyAsync();
        SyncUi();
    }

    [DllImport("user32.dll")]
    private static extern uint GetDpiForWindow(nint hwnd);

    private void ConfigureWindow()
    {
        var hwnd = WindowNative.GetWindowHandle(this);
        var windowId = Win32Interop.GetWindowIdFromWindow(hwnd);
        _appWindow = AppWindow.GetFromWindowId(windowId);

        ExtendsContentIntoTitleBar = true;
        SetTitleBar(AppTitleBar);

        var dpi = GetDpiForWindow(hwnd);
        var scale = dpi > 0 ? dpi / 96.0 : 1.0;
        _appWindow.Resize(new SizeInt32((int)Math.Round(1200 * scale), (int)Math.Round(780 * scale)));

        var iconPath = Path.Combine(AppContext.BaseDirectory, "Assets", "RunMeet.ico");
        if (File.Exists(iconPath))
            _appWindow.SetIcon(iconPath);
    }

    private void ApplyTheme()
    {
        var theme = ViewModel.IsDarkTheme ? ElementTheme.Dark : ElementTheme.Light;
        RootGrid.RequestedTheme = theme;

        var glyph = ViewModel.IsDarkTheme ? "\uE706" : "\uE708"; // Sun / Moon
        LobbyThemeIcon.Glyph = glyph;
        RoomThemeIcon.Glyph = glyph;

        if (_appWindow?.TitleBar is { } tb && AppWindowTitleBar.IsCustomizationSupported())
        {
            tb.ButtonBackgroundColor = Colors.Transparent;
            tb.ButtonInactiveBackgroundColor = Colors.Transparent;
            var fg = ViewModel.IsDarkTheme ? Colors.White : WinColor.FromArgb(255, 0x1C, 0x20, 0x35);
            tb.ButtonForegroundColor = fg;
            tb.ButtonHoverForegroundColor = fg;
            tb.ButtonHoverBackgroundColor = ViewModel.IsDarkTheme
                ? WinColor.FromArgb(0x22, 0xFF, 0xFF, 0xFF)
                : WinColor.FromArgb(0x18, 0x00, 0x00, 0x00);
        }
    }

    private async Task LoadDevicesAsync()
    {
        try
        {
            var cams = await MeetingService.GetCameraDevicesAsync();
            var mics = MeetingService.GetMicrophoneDevices();
            DispatcherQueue.TryEnqueue(() =>
            {
                _suppressDeviceSelection = true;
                try
                {
                    _cameras = cams;
                    LobbyCameraCombo.ItemsSource = cams.Select(c => c.IsVirtual ? $"{c.Name} (虚拟)" : c.Name).ToList();
                    if (cams.Count > 0)
                    {
                        var idx = cams.FindIndex(c => c.Id == ViewModel.Meeting.ActiveCameraId);
                        LobbyCameraCombo.SelectedIndex = idx >= 0 ? idx : 0;
                    }

                    _mics = mics;
                    LobbyMicCombo.ItemsSource = mics.Select(m => m.Name).ToList();
                    var micIdx = mics.FindIndex(m => m.Index == ViewModel.Meeting.ActiveMicIndex);
                    LobbyMicCombo.SelectedIndex = micIdx >= 0 ? micIdx : 0;
                }
                finally
                {
                    _suppressDeviceSelection = false;
                }
            });
        }
        catch { }
    }

    private async Task CheckUpdateSilentlyAsync()
    {
        try
        {
            var update = await UpdateService.CheckForUpdateAsync();
            if (update is not null)
            {
                DispatcherQueue.TryEnqueue(() =>
                {
                    _availableUpdate = update;
                    UpdateBannerText.Text = $"发现新版本 {update.TagName}，点击更新";
                    UpdateBannerButton.Visibility = Visibility.Visible;
                });
            }
        }
        catch { }
    }

    private async void CheckUpdate_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            VersionLabelText.Text = "正在检查…";
            var update = await UpdateService.CheckForUpdateAsync();
            VersionLabelText.Text = $"{UpdateService.CurrentVersionDisplay} · 检查更新";
            if (update is null)
            {
                await ShowMessageDialogAsync("已是最新版本", $"当前版本 {UpdateService.CurrentVersionDisplay} 已是最新。");
                return;
            }
            _availableUpdate = update;
            UpdateBannerText.Text = $"发现新版本 {update.TagName}，点击更新";
            UpdateBannerButton.Visibility = Visibility.Visible;
            await PromptAndInstallUpdateAsync(update);
        }
        catch (Exception ex)
        {
            VersionLabelText.Text = $"{UpdateService.CurrentVersionDisplay} · 检查更新";
            await ShowMessageDialogAsync("检查更新失败", $"无法连接到更新服务器：{ex.Message}");
        }
    }

    private async void InstallUpdate_Click(object sender, RoutedEventArgs e)
    {
        if (_availableUpdate is not null)
            await PromptAndInstallUpdateAsync(_availableUpdate);
    }

    private async Task PromptAndInstallUpdateAsync(UpdateInfo update)
    {
        var confirm = new ContentDialog
        {
            Title = $"发现新版本 {update.TagName}",
            Content = new ScrollViewer
            {
                MaxHeight = 260,
                Content = new TextBlock
                {
                    Text = string.IsNullOrWhiteSpace(update.ReleaseNotes)
                        ? $"当前版本 {UpdateService.CurrentVersionDisplay}，是否立即下载并安装 {update.TagName}？"
                        : update.ReleaseNotes,
                    TextWrapping = TextWrapping.Wrap
                }
            },
            PrimaryButtonText = update.IsMsi ? "立即下载并安装" : "前往下载页",
            CloseButtonText = "稍后",
            DefaultButton = ContentDialogButton.Primary,
            XamlRoot = RootGrid.XamlRoot
        };

        if (await confirm.ShowAsync() != ContentDialogResult.Primary) return;

        var bar = new ProgressBar { Minimum = 0, Maximum = 100, Width = 340, IsIndeterminate = true };
        var statusTxt = new TextBlock { Text = "正在下载安装包…" };
        var panel = new StackPanel { Spacing = 10 };
        panel.Children.Add(statusTxt);
        panel.Children.Add(bar);

        var cts = new CancellationTokenSource();
        var progressDialog = new ContentDialog
        {
            Title = $"正在更新到 {update.TagName}",
            Content = panel,
            CloseButtonText = "取消",
            XamlRoot = RootGrid.XamlRoot
        };
        progressDialog.CloseButtonClick += (_, _) => cts.Cancel();

        _ = progressDialog.ShowAsync();
        try
        {
            var progress = new Progress<double>(pct =>
            {
                bar.IsIndeterminate = false;
                bar.Value = pct;
                statusTxt.Text = $"正在下载安装包… {pct:F0}%";
            });
            var launchedInstaller = await UpdateService.DownloadAndLaunchInstallerAsync(update, progress, cts.Token);
            progressDialog.Hide();
            if (launchedInstaller)
            {
                await ViewModel.Meeting.DisposeAsync();
                Close();
            }
        }
        catch (OperationCanceledException)
        {
            progressDialog.Hide();
        }
        catch (Exception ex)
        {
            progressDialog.Hide();
            await ShowMessageDialogAsync("更新失败", ex.Message);
        }
    }

    // ==================== Video Frame Callbacks ====================

    private void OnLocalFrame(VideoFrameData frame)
    {
        if (!ViewModel.IsInMeeting)
        {
            LobbyVideoSurface.Visibility = Visibility.Visible;
            LobbyAvatarOverlay.Visibility = Visibility.Collapsed;
            LobbyVideoSurface.SetOrientation(ViewModel.Rotation, ViewModel.Mirrored);
            LobbyVideoSurface.UpdateFrame(frame);
        }
        else if (_surfaces.TryGetValue("self", out var surface))
        {
            surface.SetOrientation(ViewModel.Rotation, ViewModel.Mirrored);
            surface.UpdateFrame(frame);
        }
    }

    private void OnLocalScreenFrame(VideoFrameData frame)
    {
        if (ViewModel.IsInMeeting && _surfaces.TryGetValue("self-screen", out var surface))
        {
            surface.SetOrientation(0, false);
            surface.UpdateFrame(frame);
        }
    }

    private void OnRemoteFrame(string peerId, VideoFrameData frame)
    {
        if (_surfaces.TryGetValue(peerId, out var surface))
        {
            surface.SetOrientation(0, false);
            surface.UpdateFrame(frame);
        }
    }

    // ==================== Host Control Received ====================

    private async void HandleHostControl(string action, string fromName)
    {
        var sender = string.IsNullOrWhiteSpace(fromName) ? "主持人" : fromName;
        if (action == "kick")
        {
            await ViewModel.Meeting.LeaveAsync();
            await ShowMessageDialogAsync("已被移出会议", $"{sender} 已将你移出本次会议。");
            return;
        }

        var (title, message, onConfirm) = action switch
        {
            "request_camera" => ("主持人请求开启摄像头", $"{sender} 希望你开启摄像头，是否现在开启？",
                (Func<Task>)(async () => { if (!ViewModel.CameraOn) await ViewModel.Meeting.ToggleCameraAsync(); })),
            "request_mic" => ("主持人请求开启麦克风", $"{sender} 希望你开启麦克风，是否现在开启？",
                (Func<Task>)(async () => { if (!ViewModel.MicrophoneOn) await ViewModel.Meeting.ToggleMicrophoneAsync(); })),
            "request_share" => ("主持人请求共享屏幕", $"{sender} 希望你共享屏幕，是否选择要共享的内容？",
                (Func<Task>)ShowSourcePickerDialogAsync),
            "request_record" => ("主持人请求开启录制", $"{sender} 希望开启会议录制状态，是否同意？",
                (Func<Task>)(() => { if (!ViewModel.IsRecording) ViewModel.Meeting.ToggleRecording(); return Task.CompletedTask; })),
            _ => ("", "", null!)
        };

        if (string.IsNullOrEmpty(title)) return;

        var dialog = new ContentDialog
        {
            Title = title,
            Content = message,
            PrimaryButtonText = "同意",
            CloseButtonText = "暂不",
            DefaultButton = ContentDialogButton.Primary,
            XamlRoot = RootGrid.XamlRoot
        };
        if (await dialog.ShowAsync() == ContentDialogResult.Primary)
            await onConfirm();
    }

    // ==================== UI Synchronization ====================

    private void SyncUi()
    {
        ViewModel.RefreshFromService();

        var meetingTitle = ViewModel.MeetingTitle;
        Title = meetingTitle;
        TitleBarText.Text = ViewModel.IsInMeeting ? $"RunMeet · {meetingTitle}" : "RunMeet";

        var inMeeting = ViewModel.IsInMeeting;
        if (inMeeting && !_wasInMeeting)
        {
            _meetingStartedAt = DateTimeOffset.Now;
            DurationText.Text = "00:00";
            _durationTimer.Start();
            _stageSignature = "";
        }
        else if (!inMeeting && _wasInMeeting)
        {
            _durationTimer.Stop();
            _surfaces.Clear();
            StageContainer.Children.Clear();
            _stageSignature = "";
            ViewModel.ActiveDrawer = DrawerKind.None;
            ViewModel.IsExpanded = false;
            ViewModel.PinnedPeerId = null;
            ViewModel.PageIndex = 0;
        }
        _wasInMeeting = inMeeting;

        LobbyRoot.Visibility = inMeeting ? Visibility.Collapsed : Visibility.Visible;
        RoomRoot.Visibility = inMeeting ? Visibility.Visible : Visibility.Collapsed;

        if (!inMeeting)
            SyncLobbyUi();
        else
            SyncRoomUi();
    }

    private void SyncLobbyUi()
    {
        LobbyAvatarInitial.Text = string.IsNullOrWhiteSpace(ViewModel.DisplayName)
            ? "R"
            : ViewModel.DisplayName.Trim()[..1].ToUpperInvariant();

        if (!ViewModel.CameraOn)
        {
            LobbyVideoSurface.Visibility = Visibility.Collapsed;
            LobbyVideoSurface.Clear();
            LobbyAvatarOverlay.Visibility = Visibility.Visible;
        }

        var brandBrush = new SolidColorBrush(BrandColor);
        var idleDark = new SolidColorBrush(WinColor.FromArgb(0xD0, 0x29, 0x29, 0x33));
        var white = new SolidColorBrush(Colors.White);

        LobbyCamBtn.Background = ViewModel.CameraOn ? brandBrush : idleDark;
        LobbyCamBtn.Foreground = white;
        LobbyCamIcon.Glyph = ViewModel.CameraOn ? "\uE714" : "\uE714";
        LobbyCamBtn.Opacity = ViewModel.CameraOn ? 1.0 : 0.72;

        LobbyMicBtn.Background = ViewModel.MicrophoneOn ? brandBrush : idleDark;
        LobbyMicBtn.Foreground = white;
        LobbyMicIcon.Glyph = ViewModel.MicrophoneOn ? "\uE720" : "\uEC54";
        LobbyMicBtn.Opacity = ViewModel.MicrophoneOn ? 1.0 : 0.72;

        LobbyMirrorBtn.Background = ViewModel.Mirrored ? brandBrush : idleDark;
        LobbyMirrorBtn.Foreground = white;

        var isHostTab = LobbyModeSelector.SelectedItem == HostTab;
        JoinPanel.Visibility = isHostTab ? Visibility.Collapsed : Visibility.Visible;
        HostPanel.Visibility = isHostTab ? Visibility.Visible : Visibility.Collapsed;

        VerifiedInviteCard.Visibility = ViewModel.HasVerifiedInvite ? Visibility.Visible : Visibility.Collapsed;
        InviteInputBox.Visibility = ViewModel.HasVerifiedInvite ? Visibility.Collapsed : Visibility.Visible;
        VerifiedAddressText.Text = ViewModel.VerifiedServerAddress ?? "";

        var errText = !isHostTab && ViewModel.IsInviteInvalid
            ? "邀请不完整，请粘贴原链接或使用二维码"
            : (ViewModel.HasStatus && !ViewModel.IsConnecting ? ViewModel.Status : "");
        LobbyInfoBar.Message = errText;
        LobbyInfoBar.Severity = InfoBarSeverity.Error;
        LobbyInfoBar.IsOpen = !string.IsNullOrEmpty(errText);

        JoinButton.IsEnabled = ViewModel.CanJoin;
        JoinProgressRing.IsActive = ViewModel.IsConnecting;
        JoinProgressRing.Visibility = ViewModel.IsConnecting ? Visibility.Visible : Visibility.Collapsed;
        JoinButtonText.Text = ViewModel.IsConnecting ? "正在连接…" : "加入会议";

        QrOrCancelIcon.Glyph = ViewModel.IsConnecting ? "\uE711" : "\uED14";
        QrOrCancelText.Text = ViewModel.IsConnecting ? "取消连接" : "导入二维码";
        DisplayNameBox.IsEnabled = !ViewModel.IsConnecting && !ViewModel.IsHostStarting;

        HostStartButton.IsEnabled = ViewModel.CanHostStart;
        HostProgressRing.IsActive = ViewModel.IsHostStarting;
        HostProgressRing.Visibility = ViewModel.IsHostStarting ? Visibility.Visible : Visibility.Collapsed;
        HostStartIcon.Visibility = ViewModel.IsHostStarting ? Visibility.Collapsed : Visibility.Visible;
        HostStartText.Text = ViewModel.IsHostStarting ? "正在开启会议…" : "一键开启并作为主持人入会";
    }

    private void SyncRoomUi()
    {
        var narrow = ViewModel.IsNarrowWindow;
        var stagePeople = BuildStageParticipants();
        var focus = GetFocusParticipant(stagePeople);
        var immersive = ViewModel.IsExpanded && focus is not null;

        RoomTitleText.Text = ViewModel.MeetingTitle;
        HostBadge.Visibility = ViewModel.IsHost && !narrow ? Visibility.Visible : Visibility.Collapsed;
        RecordingBadge.Visibility = ViewModel.AnyRecording ? Visibility.Visible : Visibility.Collapsed;
        LayoutButtonText.Text = ViewModel.LayoutModeText;
        LayoutButtonText.Visibility = narrow ? Visibility.Collapsed : Visibility.Visible;
        TopInviteText.Visibility = narrow || _inviteCopiedFeedback ? Visibility.Visible : Visibility.Visible;
        if (_inviteCopiedFeedback) TopInviteText.Text = "已复制";
        else if (narrow) TopInviteText.Visibility = Visibility.Collapsed;
        else TopInviteText.Text = "复制邀请";

        RoomTopBar.Visibility = immersive ? Visibility.Collapsed : Visibility.Visible;
        CollapseImmersiveBtn.Visibility = immersive ? Visibility.Visible : Visibility.Collapsed;
        PipIcon.Glyph = ViewModel.IsCompactOverlay ? "\uE944" : "\uE8A7";
        FullScreenIcon.Glyph = ViewModel.IsFullScreen ? "\uE73F" : "\uE740";

        // Pagination for Grid / Split modes
        var pageSize = Math.Max(1, ViewModel.PageSize);
        var totalPages = ViewModel.LayoutMode == RoomLayoutMode.Focus
            ? 1
            : Math.Max(1, (int)Math.Ceiling(stagePeople.Count / (double)pageSize));
        if (ViewModel.PageIndex >= totalPages) ViewModel.PageIndex = totalPages - 1;
        PaginationBar.Visibility = ViewModel.LayoutMode != RoomLayoutMode.Focus && totalPages > 1
            ? Visibility.Visible
            : Visibility.Collapsed;
        PageIndicatorText.Text = $"{ViewModel.PageIndex + 1}/{totalPages}";

        // Status InfoBar & Screen Share Banner
        if (ViewModel.HasStatus && !immersive)
        {
            RoomStatusInfoBar.Message = ViewModel.Status;
            RoomStatusInfoBar.Severity = InfoBarSeverity.Warning;
            RoomStatusInfoBar.IsOpen = true;
        }
        else
        {
            RoomStatusInfoBar.IsOpen = false;
        }

        ShareBanner.Visibility = ViewModel.IsSharing && !immersive ? Visibility.Visible : Visibility.Collapsed;
        if (ViewModel.IsSharing)
        {
            RotateButton.Content = ViewModel.RotationText;
            MirrorButton.Content = ViewModel.MirrorText;
            QualityMenuButton.Content = $"{ViewModel.ShareQualityText} ▾";
        }

        // Dock visibility & compact adaptation
        RoomDockCard.Visibility = !immersive && !ViewModel.IsToolbarCollapsed ? Visibility.Visible : Visibility.Collapsed;
        ExpandToolbarBtn.Visibility = !immersive && ViewModel.IsToolbarCollapsed ? Visibility.Visible : Visibility.Collapsed;

        var labelVis = narrow ? Visibility.Collapsed : Visibility.Visible;
        DockMicLabel.Visibility = labelVis;
        DockCamLabel.Visibility = labelVis;
        DockShareLabel.Visibility = labelVis;
        DockRecordLabel.Visibility = labelVis;
        DockPeopleLabel.Visibility = labelVis;
        DockChatLabel.Visibility = labelVis;
        DockLeaveLabel.Visibility = labelVis;
        DockDivider.Visibility = labelVis;

        var activeBrush = new SolidColorBrush(BrandColor);
        var idleBrush = new SolidColorBrush(ViewModel.IsDarkTheme
            ? WinColor.FromArgb(255, 0x29, 0x29, 0x33)
            : WinColor.FromArgb(255, 0xEB, 0xEB, 0xF0));
        var activeFg = new SolidColorBrush(Colors.White);
        var idleFg = new SolidColorBrush(ViewModel.IsDarkTheme
            ? Colors.White
            : WinColor.FromArgb(255, 0x1C, 0x20, 0x35));
        var recordBrush = new SolidColorBrush(DangerColor);

        DockMicBtn.Background = ViewModel.MicrophoneOn ? activeBrush : idleBrush;
        DockMicBtn.Foreground = ViewModel.MicrophoneOn ? activeFg : idleFg;
        DockMicMenuBtn.Background = DockMicBtn.Background;
        DockMicMenuBtn.Foreground = DockMicBtn.Foreground;
        DockMicIcon.Glyph = ViewModel.MicrophoneOn ? "\uE720" : "\uEC54";
        DockMicLabel.Text = ViewModel.MicrophoneOn ? "静音" : "开麦";

        DockCamBtn.Background = ViewModel.CameraOn ? activeBrush : idleBrush;
        DockCamBtn.Foreground = ViewModel.CameraOn ? activeFg : idleFg;
        DockCamMenuBtn.Background = DockCamBtn.Background;
        DockCamMenuBtn.Foreground = DockCamBtn.Foreground;
        DockCamLabel.Text = ViewModel.CameraOn ? "关视频" : "视频";

        DockShareBtn.Background = ViewModel.IsSharing ? new SolidColorBrush(SuccessColor) : idleBrush;
        DockShareBtn.Foreground = ViewModel.IsSharing ? new SolidColorBrush(WinColor.FromArgb(255, 0x10, 0x14, 0x12)) : idleFg;
        DockShareLabel.Text = ViewModel.IsSharing ? "停止" : "共享";

        DockRecordBtn.Background = ViewModel.IsRecording ? recordBrush : idleBrush;
        DockRecordBtn.Foreground = ViewModel.IsRecording ? activeFg : idleFg;
        DockRecordLabel.Text = ViewModel.IsRecording ? "停录" : "录制";

        DockPeopleBtn.Background = ViewModel.ActiveDrawer == DrawerKind.People ? activeBrush : idleBrush;
        DockPeopleBtn.Foreground = ViewModel.ActiveDrawer == DrawerKind.People ? activeFg : idleFg;
        PeopleCountBadge.Value = ViewModel.Participants.Count;

        DockChatBtn.Background = ViewModel.ActiveDrawer == DrawerKind.Chat ? activeBrush : idleBrush;
        DockChatBtn.Foreground = ViewModel.ActiveDrawer == DrawerKind.Chat ? activeFg : idleFg;
        UnreadChatBadge.Visibility = ViewModel.HasUnreadChat ? Visibility.Visible : Visibility.Collapsed;
        if (ViewModel.HasUnreadChat) UnreadChatBadge.Value = ViewModel.UnreadChatCount;

        // Drawer
        SideDrawer.Visibility = ViewModel.IsDrawerOpen && !immersive && !narrow ? Visibility.Visible : Visibility.Collapsed;
        DrawerTitleText.Text = ViewModel.DrawerTitle;
        PeopleDrawerList.Visibility = ViewModel.ActiveDrawer == DrawerKind.People ? Visibility.Visible : Visibility.Collapsed;
        ChatDrawerPanel.Visibility = ViewModel.ActiveDrawer == DrawerKind.Chat ? Visibility.Visible : Visibility.Collapsed;

        // Rebuild stage when topology/layout/page changes
        var sig = $"{ViewModel.LayoutMode}|{ViewModel.PageIndex}|{pageSize}|{focus?.Id}|{immersive}|{narrow}|{ViewModel.IsDarkTheme}|" +
                  string.Join(",", stagePeople.Select(p => $"{p.Id}:{p.MicrophoneOn}:{p.CameraOn}:{p.Sharing}:{p.CanCrop}:{p.Recording}:{p.Speaking}:{p.IsScreenShareTile}"));
        if (sig != _stageSignature)
        {
            _stageSignature = sig;
            RebuildStage(stagePeople, focus, immersive);
        }

        if (_surfaces.TryGetValue("self", out var selfSurface))
            selfSurface.SetOrientation(ViewModel.Rotation, ViewModel.Mirrored);
    }

    private List<ParticipantItem> BuildStageParticipants()
    {
        var list = new List<ParticipantItem>();
        if (ViewModel.IsSharing)
        {
            list.Add(new ParticipantItem
            {
                Id = "self-screen",
                Name = "我的屏幕共享（预览）",
                IsLocal = true,
                IsScreenShareTile = true,
                Sharing = true,
                MicrophoneOn = ViewModel.MicrophoneOn,
                CameraOn = true,
                ColorIndex = 0
            });
        }
        list.AddRange(ViewModel.Participants);
        return list;
    }

    private ParticipantItem? GetFocusParticipant(List<ParticipantItem> stagePeople)
    {
        if (ViewModel.LayoutMode != RoomLayoutMode.Focus) return null;
        if (ViewModel.PinnedPeerId is not null)
        {
            var pinned = stagePeople.FirstOrDefault(p => p.Id == ViewModel.PinnedPeerId);
            if (pinned is not null) return pinned;
        }
        var remoteShare = stagePeople.FirstOrDefault(p => p.Sharing && !p.IsLocal);
        if (remoteShare is not null) return remoteShare;
        var localShare = stagePeople.FirstOrDefault(p => p.IsScreenShareTile);
        if (localShare is not null) return localShare;
        var speaker = stagePeople.FirstOrDefault(p => p.Speaking && !p.IsLocal);
        return speaker ?? stagePeople.FirstOrDefault();
    }

    private void RebuildStage(List<ParticipantItem> stagePeople, ParticipantItem? focus, bool immersive)
    {
        StageContainer.Children.Clear();
        _surfaces.Clear();

        if (ViewModel.LayoutMode == RoomLayoutMode.Focus && focus is not null)
        {
            var grid = new Grid { RowSpacing = 8 };
            grid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
            var others = stagePeople.Where(p => p.Id != focus.Id).ToList();
            if (!immersive && !ViewModel.IsNarrowWindow && others.Count > 0)
                grid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(100) });

            var mainTile = BuildParticipantTile(focus, isFocused: true, small: false);
            Grid.SetRow(mainTile, 0);
            grid.Children.Add(mainTile);

            if (!immersive && !ViewModel.IsNarrowWindow && others.Count > 0)
            {
                var strip = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
                foreach (var other in others)
                {
                    var thumb = BuildParticipantTile(other, isFocused: false, small: true);
                    thumb.Width = 160;
                    strip.Children.Add(thumb);
                }
                var scroll = new ScrollViewer
                {
                    HorizontalScrollBarVisibility = ScrollBarVisibility.Auto,
                    VerticalScrollBarVisibility = ScrollBarVisibility.Disabled,
                    Content = strip
                };
                Grid.SetRow(scroll, 1);
                grid.Children.Add(scroll);
            }
            StageContainer.Children.Add(grid);
            return;
        }

        // Grid or Split mode with pagination
        var pageSize = Math.Max(1, ViewModel.PageSize);
        var pageItems = stagePeople.Skip(ViewModel.PageIndex * pageSize).Take(pageSize).ToList();
        if (pageItems.Count == 0) return;

        int cols = ViewModel.LayoutMode == RoomLayoutMode.Split
            ? (pageItems.Count == 1 || ViewModel.IsNarrowWindow ? 1 : 2)
            : (pageItems.Count <= 1 ? 1 : (pageItems.Count > 4 ? 3 : 2));
        int rows = (int)Math.Ceiling(pageItems.Count / (double)cols);

        var pagedGrid = new Grid { ColumnSpacing = 10, RowSpacing = 10 };
        for (int c = 0; c < cols; c++) pagedGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        for (int r = 0; r < rows; r++) pagedGrid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });

        for (int i = 0; i < pageItems.Count; i++)
        {
            var tile = BuildParticipantTile(pageItems[i], isFocused: ViewModel.LayoutMode == RoomLayoutMode.Split, small: false);
            Grid.SetRow(tile, i / cols);
            Grid.SetColumn(tile, i % cols);
            pagedGrid.Children.Add(tile);
        }
        StageContainer.Children.Add(pagedGrid);
    }

    private Border BuildParticipantTile(ParticipantItem person, bool isFocused, bool small)
    {
        var borderColor = person.Speaking
            ? SuccessColor
            : (ViewModel.IsDarkTheme ? WinColor.FromArgb(0x26, 0xFF, 0xFF, 0xFF) : WinColor.FromArgb(0x20, 0x00, 0x00, 0x00));

        var border = new Border
        {
            CornerRadius = new CornerRadius(small ? 10 : 14),
            BorderThickness = new Thickness(person.Speaking ? 2.5 : 1),
            BorderBrush = new SolidColorBrush(borderColor),
            Background = new LinearGradientBrush
            {
                StartPoint = new WinPoint(0, 0),
                EndPoint = new WinPoint(1, 1),
                GradientStops =
                {
                    new GradientStop { Color = TileTones[person.ColorIndex % TileTones.Length], Offset = 0 },
                    new GradientStop { Color = WinColor.FromArgb(255, 0x1A, 0x1A, 0x22), Offset = 1 }
                }
            }
        };

        var root = new Grid();
        bool showVideo = person.IsScreenShareTile || person.CameraOn || (person.Sharing && !person.IsLocal);
        if (showVideo)
        {
            var surface = new VideoSurface
            {
                VideoStretch = person.IsLocal && !person.IsScreenShareTile ? Stretch.UniformToFill : Stretch.Uniform,
                EnableZoom = isFocused && person.Sharing && !person.IsLocal,
                CanCrop = person.CanCrop && !person.IsLocal
            };
            if (person.CanCrop && !person.IsLocal)
            {
                var peerId = person.Id;
                surface.RoiRequested += roi => ViewModel.Meeting.RequestPeerZoom(peerId, roi);
            }
            if (person.IsLocal && !person.IsScreenShareTile)
                surface.SetOrientation(ViewModel.Rotation, ViewModel.Mirrored);

            _surfaces[person.Id] = surface;

            if (person.IsScreenShareTile && ViewModel.Meeting.LocalScreenFrame is { } lsf)
                surface.UpdateFrame(lsf);
            else if (person.IsLocal && ViewModel.Meeting.LocalPreviewFrame is { } lf)
                surface.UpdateFrame(lf);
            else if (!person.IsLocal && ViewModel.Meeting.Peers.FirstOrDefault(p => p.Id == person.Id)?.LatestFrame is { } rf)
                surface.UpdateFrame(rf);

            root.Children.Add(surface);
        }
        else
        {
            var avatarSize = small ? 36 : (ViewModel.IsNarrowWindow ? 56 : 80);
            var stack = new StackPanel { HorizontalAlignment = HorizontalAlignment.Center, VerticalAlignment = VerticalAlignment.Center, Spacing = 10 };
            stack.Children.Add(new Border
            {
                Width = avatarSize,
                Height = avatarSize,
                CornerRadius = new CornerRadius(avatarSize / 2.0),
                Background = new SolidColorBrush(AvatarColors[person.ColorIndex % AvatarColors.Length]),
                Child = new TextBlock
                {
                    Text = person.Initial,
                    FontSize = small ? 15 : 28,
                    FontWeight = Microsoft.UI.Text.FontWeights.SemiBold,
                    Foreground = new SolidColorBrush(WinColor.FromArgb(255, 0x1C, 0x20, 0x35)),
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center
                }
            });
            if (ViewModel.Participants.Count == 1 && !small && !ViewModel.IsNarrowWindow)
            {
                stack.Children.Add(new TextBlock
                {
                    Text = "等待其他成员加入 · 点击右上角复制邀请",
                    Foreground = new SolidColorBrush(WinColor.FromArgb(255, 0xB7, 0xBC, 0xD0)),
                    HorizontalAlignment = HorizontalAlignment.Center,
                    FontSize = 13
                });
            }
            root.Children.Add(stack);
        }

        // Bottom-left name & mic pill
        var pill = new Border
        {
            HorizontalAlignment = HorizontalAlignment.Left,
            VerticalAlignment = VerticalAlignment.Bottom,
            Margin = new Thickness(small ? 6 : 12),
            CornerRadius = new CornerRadius(8),
            Background = new SolidColorBrush(WinColor.FromArgb(0xC8, 0x14, 0x14, 0x18)),
            Padding = new Thickness(8, small ? 3 : 5, 8, small ? 3 : 5),
            Child = new StackPanel
            {
                Orientation = Orientation.Horizontal,
                Spacing = 6,
                Children =
                {
                    new FontIcon
                    {
                        Glyph = person.IsScreenShareTile ? "\uE7F4" : (person.MicrophoneOn ? "\uE720" : "\uEC54"),
                        FontSize = 12,
                        Foreground = new SolidColorBrush(person.IsScreenShareTile || person.MicrophoneOn
                            ? SuccessColor
                            : WinColor.FromArgb(255, 0xB7, 0xBC, 0xD0))
                    },
                    new TextBlock
                    {
                        Text = person.Name,
                        FontSize = small ? 11 : 12,
                        Foreground = new SolidColorBrush(Colors.White),
                        TextTrimming = TextTrimming.CharacterEllipsis
                    }
                }
            }
        };
        root.Children.Add(pill);

        if (person.Recording)
        {
            root.Children.Add(new Border
            {
                HorizontalAlignment = HorizontalAlignment.Left,
                VerticalAlignment = VerticalAlignment.Top,
                Margin = new Thickness(10),
                CornerRadius = new CornerRadius(8),
                Background = new SolidColorBrush(DangerColor),
                Padding = new Thickness(8, 3, 8, 3),
                Child = new TextBlock { Text = "录制中", FontSize = 11, Foreground = new SolidColorBrush(Colors.White) }
            });
        }

        if (person.CanCrop && isFocused && person.Sharing && !person.IsLocal)
        {
            root.Children.Add(new Border
            {
                HorizontalAlignment = HorizontalAlignment.Right,
                VerticalAlignment = VerticalAlignment.Top,
                Margin = new Thickness(10),
                CornerRadius = new CornerRadius(8),
                Background = new SolidColorBrush(WinColor.FromArgb(0xC8, 0x14, 0x14, 0x18)),
                Padding = new Thickness(8, 3, 8, 3),
                Child = new TextBlock { Text = "滚轮缩放 · 1:1 局部清晰", FontSize = 11, Foreground = new SolidColorBrush(BrandHoverColor) }
            });
        }

        if (!(isFocused && person.Sharing && !person.IsLocal))
        {
            border.Tapped += (_, _) =>
            {
                ViewModel.PinnedPeerId = ViewModel.PinnedPeerId == person.Id ? null : person.Id;
                SyncRoomUi();
            };
        }

        border.Child = root;
        return border;
    }

    // ==================== Event Handlers ====================

    private void RootGrid_SizeChanged(object sender, SizeChangedEventArgs e)
    {
        var narrow = e.NewSize.Width < 560;
        if (ViewModel.IsNarrowWindow != narrow)
        {
            ViewModel.IsNarrowWindow = narrow;
            if (ViewModel.IsInMeeting) SyncRoomUi();
        }
    }

    private void ToggleTheme_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.IsDarkTheme = !ViewModel.IsDarkTheme;
        ApplyTheme();
        SyncUi();
    }

    private void TogglePip_Click(object sender, RoutedEventArgs e)
    {
        if (_appWindow is null) return;
        if (!ViewModel.IsCompactOverlay)
        {
            _appWindow.SetPresenter(AppWindowPresenterKind.CompactOverlay);
            ViewModel.IsCompactOverlay = true;
            ViewModel.IsFullScreen = false;
        }
        else
        {
            _appWindow.SetPresenter(AppWindowPresenterKind.Overlapped);
            ViewModel.IsCompactOverlay = false;
        }
        SyncRoomUi();
    }

    private void ToggleFullScreen_Click(object sender, RoutedEventArgs e)
    {
        if (_appWindow is null) return;
        if (!ViewModel.IsFullScreen)
        {
            _appWindow.SetPresenter(AppWindowPresenterKind.FullScreen);
            ViewModel.IsFullScreen = true;
            ViewModel.IsCompactOverlay = false;
        }
        else
        {
            _appWindow.SetPresenter(AppWindowPresenterKind.Overlapped);
            ViewModel.IsFullScreen = false;
        }
        SyncRoomUi();
    }

    private void LobbyModeSelector_SelectionChanged(SelectorBar sender, SelectorBarSelectionChangedEventArgs args)
    {
        if (JoinPanel is null || HostPanel is null) return;
        SyncLobbyUi();
    }

    private void LobbyInput_Changed(object sender, TextChangedEventArgs e) => SyncLobbyUi();

    private void HostAdminKeyBox_PasswordChanged(object sender, RoutedEventArgs e)
    {
        ViewModel.HostAdminKey = HostAdminKeyBox.Password;
        SyncLobbyUi();
    }

    private async void LobbyCameraCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressDeviceSelection) return;
        var idx = LobbyCameraCombo.SelectedIndex;
        if (idx >= 0 && idx < _cameras.Count)
            await ViewModel.Meeting.SelectCameraAsync(_cameras[idx].Id);
    }

    private async void LobbyMicCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_suppressDeviceSelection) return;
        var idx = LobbyMicCombo.SelectedIndex;
        if (idx >= 0 && idx < _mics.Count)
            await ViewModel.Meeting.SelectMicrophoneAsync(_mics[idx].Index);
    }

    private void ClearInvite_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.Invite = "";
        SyncLobbyUi();
    }

    private async void JoinButton_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.Meeting.IsHost = false;
        await ViewModel.Meeting.JoinAsync(ViewModel.Invite, ViewModel.DisplayName);
    }

    private async void HostStartButton_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.HostAdminKey = HostAdminKeyBox.Password;
        SyncLobbyUi();
        var err = await ViewModel.StartHostedMeetingAsync();
        if (!string.IsNullOrEmpty(err))
        {
            LobbyInfoBar.Message = err;
            LobbyInfoBar.Severity = InfoBarSeverity.Error;
            LobbyInfoBar.IsOpen = true;
        }
        SyncLobbyUi();
    }

    private async void QrOrCancel_Click(object sender, RoutedEventArgs e)
    {
        if (ViewModel.IsConnecting)
        {
            await ViewModel.Meeting.LeaveAsync();
            return;
        }

        try
        {
            var picker = new FileOpenPicker();
            picker.FileTypeFilter.Add(".png");
            picker.FileTypeFilter.Add(".jpg");
            picker.FileTypeFilter.Add(".jpeg");
            picker.FileTypeFilter.Add(".bmp");
            picker.FileTypeFilter.Add(".webp");
            InitializeWithWindow.Initialize(picker, WindowNative.GetWindowHandle(this));

            var file = await picker.PickSingleFileAsync();
            if (file is null) return;

            var decoded = await QrCodeService.DecodeFromFileAsync(file);
            if (!string.IsNullOrEmpty(decoded) && InviteParser.TryParse(decoded, out _))
            {
                ViewModel.Invite = decoded;
                ViewModel.Meeting.ClearStatus();
                SyncLobbyUi();
            }
            else
            {
                await ShowMessageDialogAsync("无法识别会议二维码", "请确认所选图片包含清晰的 RunMeet 会议二维码。");
            }
        }
        catch (Exception ex)
        {
            await ShowMessageDialogAsync("导入二维码失败", ex.Message);
        }
    }

    private async void PasteInvite_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            var content = Clipboard.GetContent();
            if (content.Contains(StandardDataFormats.Text))
            {
                ViewModel.Invite = (await content.GetTextAsync()).Trim();
                SyncLobbyUi();
            }
        }
        catch { }
    }

    private async void Help_Click(object sender, RoutedEventArgs e)
    {
        await ShowMessageDialogAsync("如何加入或发起会议？",
            "加入会议：向组织者索取会议邀请链接或二维码，粘贴或导入后填写显示名称即可入会。\n\n便捷开会：切换到「便捷开会」，填入 RunMeet 服务端地址（如 127.0.0.1:8443）和管理密钥（admin.key），一键开启并作为主持人进入会议。\n\n麦克风和摄像头默认关闭，可在预览区底部随时选择物理或虚拟设备。");
    }

    private async void MicToggle_Click(object sender, RoutedEventArgs e) =>
        await ViewModel.Meeting.ToggleMicrophoneAsync();

    private async void CamToggle_Click(object sender, RoutedEventArgs e) =>
        await ViewModel.Meeting.ToggleCameraAsync();

    private void RecordToggle_Click(object sender, RoutedEventArgs e) =>
        ViewModel.Meeting.ToggleRecording();

    private async void ShareToggle_Click(object sender, RoutedEventArgs e)
    {
        if (ViewModel.IsSharing)
        {
            ViewModel.Meeting.StopScreenShare();
            return;
        }
        await ShowSourcePickerDialogAsync();
    }

    private async Task ShowSourcePickerDialogAsync()
    {
        bool windowMode = false;
        ShareQuality selectedQuality = ViewModel.ShareQuality;
        DesktopSourceItem? selectedSource = null;

        var modePanel = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8 };
        var screenBtn = new RadioButton { Content = "整个屏幕", IsChecked = true, GroupName = "ShareMode" };
        var windowBtn = new RadioButton { Content = "单个窗口", GroupName = "ShareMode" };
        modePanel.Children.Add(screenBtn);
        modePanel.Children.Add(windowBtn);

        var sourceList = new ListView { Height = 220, SelectionMode = ListViewSelectionMode.Single };

        void ReloadSources()
        {
            var items = MeetingService.GetDesktopSources(windowMode);
            sourceList.ItemsSource = items;
            sourceList.DisplayMemberPath = nameof(DesktopSourceItem.Title);
            if (items.Count > 0) sourceList.SelectedIndex = 0;
        }

        screenBtn.Checked += (_, _) => { windowMode = false; ReloadSources(); };
        windowBtn.Checked += (_, _) => { windowMode = true; ReloadSources(); };
        sourceList.SelectionChanged += (_, _) => selectedSource = sourceList.SelectedItem as DesktopSourceItem;

        var qualityBox = new ComboBox
        {
            Header = "共享画质",
            HorizontalAlignment = HorizontalAlignment.Stretch,
            ItemsSource = new[] { "文字清晰 · 12 fps", "动态流畅 · 30 fps", "节省流量 · 8 fps" },
            SelectedIndex = (int)selectedQuality
        };
        qualityBox.SelectionChanged += (_, _) =>
        {
            selectedQuality = qualityBox.SelectedIndex switch
            {
                1 => ShareQuality.Motion,
                2 => ShareQuality.Low,
                _ => ShareQuality.Document
            };
        };

        ReloadSources();

        var container = new StackPanel { Spacing = 12, MinWidth = 420 };
        container.Children.Add(modePanel);
        container.Children.Add(sourceList);
        container.Children.Add(qualityBox);

        var dialog = new ContentDialog
        {
            Title = "选择共享内容",
            Content = container,
            PrimaryButtonText = "开始共享",
            CloseButtonText = "取消",
            DefaultButton = ContentDialogButton.Primary,
            XamlRoot = RootGrid.XamlRoot
        };

        if (await dialog.ShowAsync() == ContentDialogResult.Primary && selectedSource is not null)
            ViewModel.Meeting.StartScreenShare(selectedSource, selectedQuality);
    }

    private void CopyInvite_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.CopyInviteCommand.Execute(null);
        _inviteCopiedFeedback = true;
        SyncRoomUi();
        var t = new DispatcherTimer { Interval = TimeSpan.FromSeconds(1.8) };
        t.Tick += (_, _) =>
        {
            t.Stop();
            _inviteCopiedFeedback = false;
            if (ViewModel.IsInMeeting) SyncRoomUi();
        };
        t.Start();
    }

    private void CycleLayout_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.CycleLayoutCommand.Execute(null);
        SyncRoomUi();
    }

    private void PrevPage_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.PageIndex = Math.Max(0, ViewModel.PageIndex - 1);
        SyncRoomUi();
    }

    private void NextPage_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.PageIndex++;
        SyncRoomUi();
    }

    private void ToggleExpand_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.IsExpanded = !ViewModel.IsExpanded;
        if (ViewModel.IsExpanded) ViewModel.ActiveDrawer = DrawerKind.None;
        SyncRoomUi();
    }

    private void Rotate_Click(object sender, RoutedEventArgs e) => ViewModel.Meeting.Rotate();
    private void Mirror_Click(object sender, RoutedEventArgs e) => ViewModel.Meeting.ToggleMirror();
    private void QualityDocument_Click(object sender, RoutedEventArgs e) => ViewModel.Meeting.SetShareQuality(ShareQuality.Document);
    private void QualityMotion_Click(object sender, RoutedEventArgs e) => ViewModel.Meeting.SetShareQuality(ShareQuality.Motion);
    private void QualityLow_Click(object sender, RoutedEventArgs e) => ViewModel.Meeting.SetShareQuality(ShareQuality.Low);
    private void RoomStatusInfoBar_Closed(InfoBar sender, InfoBarClosedEventArgs args) => ViewModel.Meeting.ClearStatus();

    private void MicMenu_Click(object sender, RoutedEventArgs e)
    {
        MicFlyout.Items.Clear();
        var devices = MeetingService.GetMicrophoneDevices();
        _mics = devices;
        foreach (var d in devices)
        {
            var item = new ToggleMenuFlyoutItem
            {
                Text = d.Name,
                IsChecked = d.Index == ViewModel.Meeting.ActiveMicIndex
            };
            var index = d.Index;
            item.Click += async (_, _) => await ViewModel.Meeting.SelectMicrophoneAsync(index);
            MicFlyout.Items.Add(item);
        }
    }

    private async void CameraMenu_Click(object sender, RoutedEventArgs e)
    {
        CameraFlyout.Items.Clear();
        var devices = await MeetingService.GetCameraDevicesAsync();
        _cameras = devices;
        if (devices.Count == 0)
        {
            CameraFlyout.Items.Add(new MenuFlyoutItem { Text = "未检测到摄像头", IsEnabled = false });
            return;
        }
        foreach (var d in devices)
        {
            var item = new ToggleMenuFlyoutItem
            {
                Text = d.IsVirtual ? $"{d.Name} (虚拟)" : d.Name,
                IsChecked = d.Id == ViewModel.Meeting.ActiveCameraId
            };
            var id = d.Id;
            item.Click += async (_, _) => await ViewModel.Meeting.SelectCameraAsync(id);
            CameraFlyout.Items.Add(item);
        }
    }

    private void HostControlMenu_Click(object sender, RoutedEventArgs e)
    {
        if (sender is not Button btn || btn.Tag is not string peerId) return;
        var flyout = new MenuFlyout();

        void AddItem(string text, string action, bool danger = false)
        {
            var item = new MenuFlyoutItem { Text = text };
            if (danger) item.Foreground = new SolidColorBrush(DangerColor);
            item.Click += (_, _) => ViewModel.Meeting.SendHostControl(peerId, action);
            flyout.Items.Add(item);
        }

        AddItem("请求开启摄像头", "request_camera");
        AddItem("请求开启麦克风", "request_mic");
        AddItem("请求共享屏幕", "request_share");
        AddItem("请求开启录制", "request_record");
        flyout.Items.Add(new MenuFlyoutSeparator());
        AddItem("移出会议", "kick", danger: true);

        flyout.ShowAt(btn);
    }

    private void PeopleDrawer_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.ToggleDrawer(DrawerKind.People);
        SyncRoomUi();
    }

    private void ChatDrawer_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.ToggleDrawer(DrawerKind.Chat);
        SyncRoomUi();
    }

    private void CloseDrawer_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.ActiveDrawer = DrawerKind.None;
        SyncRoomUi();
    }

    private void PeopleList_ItemClick(object sender, ItemClickEventArgs e)
    {
        if (e.ClickedItem is ParticipantItem p)
        {
            ViewModel.PinnedPeerId = p.Id;
            ViewModel.ActiveDrawer = DrawerKind.None;
            SyncRoomUi();
        }
    }

    private void SendChat_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.SendChatCommand.Execute(null);
        ChatInputBox.Text = "";
        if (ViewModel.Messages.Count > 0)
            ChatListView.ScrollIntoView(ViewModel.Messages[^1]);
    }

    private void ChatInputBox_KeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key == VirtualKey.Enter)
        {
            SendChat_Click(sender, new RoutedEventArgs());
            e.Handled = true;
        }
    }

    private void CollapseToolbar_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.IsToolbarCollapsed = true;
        SyncRoomUi();
    }

    private void ExpandToolbar_Click(object sender, RoutedEventArgs e)
    {
        ViewModel.IsToolbarCollapsed = false;
        SyncRoomUi();
    }

    private async void LeaveButton_Click(object sender, RoutedEventArgs e)
    {
        if (ViewModel.IsHost &&
            !string.IsNullOrEmpty(ViewModel.Meeting.HostedServerAddress) &&
            !string.IsNullOrEmpty(ViewModel.Meeting.HostedAdminKey) &&
            !string.IsNullOrEmpty(ViewModel.Meeting.HostedMeetingId))
        {
            var hostDialog = new ContentDialog
            {
                Title = "离开或结束会议",
                Content = "你是本次会议的主持人。可以选择仅自己离开（其他成员继续开会），或结束全员会议。",
                PrimaryButtonText = "结束全员会议",
                SecondaryButtonText = "仅自己离开",
                CloseButtonText = "返回会议",
                DefaultButton = ContentDialogButton.Close,
                XamlRoot = RootGrid.XamlRoot
            };
            var res = await hostDialog.ShowAsync();
            if (res == ContentDialogResult.Primary)
            {
                try
                {
                    await HostMeetingService.EndMeetingAsync(
                        ViewModel.Meeting.HostedServerAddress!,
                        ViewModel.Meeting.HostedAdminKey!,
                        ViewModel.Meeting.HostedMeetingId!);
                }
                catch { }
                await ViewModel.Meeting.LeaveAsync();
            }
            else if (res == ContentDialogResult.Secondary)
            {
                await ViewModel.Meeting.LeaveAsync();
            }
            return;
        }

        var dialog = new ContentDialog
        {
            Title = "离开会议？",
            Content = ViewModel.IsSharing ? "离开后将停止共享屏幕。" : "其他成员可以继续开会。",
            PrimaryButtonText = "离开会议",
            CloseButtonText = "返回会议",
            DefaultButton = ContentDialogButton.Close,
            XamlRoot = RootGrid.XamlRoot
        };
        if (await dialog.ShowAsync() == ContentDialogResult.Primary)
            await ViewModel.Meeting.LeaveAsync();
    }

    private void RootGrid_KeyDown(object sender, KeyRoutedEventArgs e)
    {
        if (e.Key != VirtualKey.Escape) return;
        if (ViewModel.IsFullScreen)
        {
            ToggleFullScreen_Click(sender, new RoutedEventArgs());
            e.Handled = true;
            return;
        }
        if (!ViewModel.IsInMeeting) return;
        if (ViewModel.IsDrawerOpen)
            ViewModel.ActiveDrawer = DrawerKind.None;
        else if (ViewModel.IsExpanded)
            ViewModel.IsExpanded = false;
        else if (ViewModel.PinnedPeerId is not null)
            ViewModel.PinnedPeerId = null;
        else
            return;

        SyncRoomUi();
        e.Handled = true;
    }

    private async Task ShowMessageDialogAsync(string title, string message)
    {
        var dialog = new ContentDialog
        {
            Title = title,
            Content = message,
            CloseButtonText = "知道了",
            XamlRoot = RootGrid.XamlRoot
        };
        await dialog.ShowAsync();
    }
}
