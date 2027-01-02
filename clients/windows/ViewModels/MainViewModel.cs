using System.Collections.ObjectModel;
using System.Windows.Input;
using RunMeet.Windows.Models;
using RunMeet.Windows.Services;
using Windows.ApplicationModel.DataTransfer;

namespace RunMeet.Windows.ViewModels;

public sealed class ParticipantItem
{
    public string Id { get; init; } = "";
    public string Name { get; init; } = "";
    public bool IsLocal { get; init; }
    public bool IsScreenShareTile { get; init; }
    public bool MicrophoneOn { get; init; }
    public bool CameraOn { get; init; }
    public bool Sharing { get; init; }
    public bool CanCrop { get; init; }
    public bool Recording { get; init; }
    public bool Speaking { get; init; }
    public bool CanHostControl { get; init; }
    public int ColorIndex { get; init; }
    public string Initial => string.IsNullOrWhiteSpace(Name) ? "?" : Name.Trim()[..1].ToUpperInvariant();
    public string SubStatus => (Sharing, Recording) switch
    {
        (true, true) => "共享中 · 录制中",
        (true, false) => "共享中",
        (false, true) => "录制中",
        _ => ""
    };
}

public sealed class MainViewModel : ObservableObject
{
    private readonly MeetingService _meeting;
    private int _readChatCount;

    public MainViewModel(MeetingService meeting, string? initialInvite = null)
    {
        _meeting = meeting;
        var saved = AppSettingsService.Load();
        _displayName = string.IsNullOrWhiteSpace(saved.DisplayName) ? Environment.UserName : saved.DisplayName;
        _invite = !string.IsNullOrWhiteSpace(initialInvite) ? initialInvite : saved.LastInvite;
        _hostServerAddress = string.IsNullOrWhiteSpace(saved.HostServerAddress) ? "127.0.0.1:8443" : saved.HostServerAddress;
        _hostAdminKey = saved.HostAdminKey;
        _hostTitle = string.IsNullOrWhiteSpace(saved.HostTitle) ? "即时会议" : saved.HostTitle;

        JoinCommand = new AsyncRelayCommand(JoinAsync, () => CanJoin);
        CancelCommand = new AsyncRelayCommand(() => _meeting.LeaveAsync());
        LeaveCommand = new AsyncRelayCommand(() => _meeting.LeaveAsync());
        ToggleMicrophoneCommand = new AsyncRelayCommand(() => _meeting.ToggleMicrophoneAsync());
        ToggleCameraCommand = new AsyncRelayCommand(() => _meeting.ToggleCameraAsync());
        CopyInviteCommand = new RelayCommand(CopyInvite);
        SendChatCommand = new RelayCommand(SendChat);
        DismissStatusCommand = new RelayCommand(() => _meeting.ClearStatus());
        RotateCommand = new RelayCommand(() => _meeting.Rotate());
        ToggleMirrorCommand = new RelayCommand(() => _meeting.ToggleMirror());
        CycleLayoutCommand = new RelayCommand(CycleLayout);
    }

    public MeetingService Meeting => _meeting;

    public ObservableCollection<ParticipantItem> Participants { get; } = new();
    public ObservableCollection<ChatMessageModel> Messages { get; } = new();

    public ICommand JoinCommand { get; }
    public ICommand CancelCommand { get; }
    public ICommand LeaveCommand { get; }
    public ICommand ToggleMicrophoneCommand { get; }
    public ICommand ToggleCameraCommand { get; }
    public ICommand CopyInviteCommand { get; }
    public ICommand SendChatCommand { get; }
    public ICommand DismissStatusCommand { get; }
    public ICommand RotateCommand { get; }
    public ICommand ToggleMirrorCommand { get; }
    public ICommand CycleLayoutCommand { get; }

    // ==================== Theme & Window Mode ====================
    private bool _isDarkTheme = true;
    public bool IsDarkTheme
    {
        get => _isDarkTheme;
        set => Set(ref _isDarkTheme, value);
    }

    private bool _isCompactOverlay;
    public bool IsCompactOverlay
    {
        get => _isCompactOverlay;
        set => Set(ref _isCompactOverlay, value);
    }

    private bool _isFullScreen;
    public bool IsFullScreen
    {
        get => _isFullScreen;
        set => Set(ref _isFullScreen, value);
    }

    private bool _isNarrowWindow;
    public bool IsNarrowWindow
    {
        get => _isNarrowWindow;
        set => Set(ref _isNarrowWindow, value);
    }

    // ==================== Lobby: Join & Quick Host ====================
    private string _displayName = "";
    public string DisplayName
    {
        get => _displayName;
        set
        {
            var v = value.Length > 24 ? value[..24] : value;
            if (Set(ref _displayName, v))
            {
                OnPropertyChanged(nameof(CanJoin));
                OnPropertyChanged(nameof(CanHostStart));
            }
        }
    }

    private string _invite = "";
    public string Invite
    {
        get => _invite;
        set
        {
            var v = value?.Trim() ?? "";
            if (Set(ref _invite, v))
            {
                OnPropertyChanged(nameof(VerifiedServerAddress));
                OnPropertyChanged(nameof(HasVerifiedInvite));
                OnPropertyChanged(nameof(IsInviteInvalid));
                OnPropertyChanged(nameof(CanJoin));
            }
        }
    }

    private string _hostServerAddress = "127.0.0.1:8443";
    public string HostServerAddress
    {
        get => _hostServerAddress;
        set
        {
            if (Set(ref _hostServerAddress, value)) OnPropertyChanged(nameof(CanHostStart));
        }
    }

    private string _hostAdminKey = "";
    public string HostAdminKey
    {
        get => _hostAdminKey;
        set
        {
            if (Set(ref _hostAdminKey, value)) OnPropertyChanged(nameof(CanHostStart));
        }
    }

    private string _hostTitle = "即时会议";
    public string HostTitle
    {
        get => _hostTitle;
        set => Set(ref _hostTitle, value.Length > 40 ? value[..40] : value);
    }

    private bool _isHostStarting;
    public bool IsHostStarting
    {
        get => _isHostStarting;
        set
        {
            if (Set(ref _isHostStarting, value)) OnPropertyChanged(nameof(CanHostStart));
        }
    }

    public string? VerifiedServerAddress => InviteParser.GetAddress(_invite);
    public bool HasVerifiedInvite => VerifiedServerAddress is not null;
    public bool IsInviteInvalid => !string.IsNullOrWhiteSpace(_invite) && !HasVerifiedInvite;
    public bool CanJoin => !IsConnecting && !IsInMeeting && !string.IsNullOrWhiteSpace(_displayName) && HasVerifiedInvite;
    public bool CanHostStart => !IsHostStarting && !IsConnecting && !IsInMeeting &&
                                !string.IsNullOrWhiteSpace(_displayName) &&
                                !string.IsNullOrWhiteSpace(_hostServerAddress) &&
                                !string.IsNullOrWhiteSpace(_hostAdminKey);

    // ==================== Meeting State ====================
    public bool IsInMeeting => _meeting.IsInMeeting;
    public bool IsConnecting => _meeting.IsConnecting;
    public bool IsHost => _meeting.IsHost;
    public string MeetingTitle => string.IsNullOrEmpty(_meeting.Title) ? "RunMeet" : _meeting.Title;
    public string Status => _meeting.Status;
    public bool HasStatus => !string.IsNullOrWhiteSpace(_meeting.Status);

    public bool MicrophoneOn => _meeting.MicrophoneOn;
    public bool CameraOn => _meeting.CameraOn;
    public bool IsSharing => _meeting.IsSharing;
    public bool IsRecording => _meeting.IsRecording;
    public ShareQuality ShareQuality => _meeting.ShareQuality;
    public string ShareQualityText => $"{ShareQuality.Label()} · {ShareQuality.Fps()} fps";
    public int Rotation => _meeting.Rotation;
    public string RotationText => $"旋转 {Rotation}°";
    public bool Mirrored => _meeting.Mirrored;
    public string MirrorText => Mirrored ? "取消镜像" : "镜像";
    public bool AnyRecording => _meeting.IsRecording || Participants.Any(p => p.Recording);

    // ==================== Layout & Pagination ====================
    private RoomLayoutMode _layoutMode = RoomLayoutMode.Focus;
    public RoomLayoutMode LayoutMode
    {
        get => _layoutMode;
        set
        {
            if (Set(ref _layoutMode, value))
            {
                _pageIndex = 0;
                OnPropertyChanged(nameof(LayoutModeText));
                OnPropertyChanged(nameof(PageIndex));
            }
        }
    }

    private int _pageIndex;
    public int PageIndex
    {
        get => _pageIndex;
        set => Set(ref _pageIndex, Math.Max(0, value));
    }

    public int PageSize => LayoutMode switch
    {
        RoomLayoutMode.Grid => IsNarrowWindow ? 2 : 6,
        RoomLayoutMode.Split => 2,
        _ => 1
    };

    public string LayoutModeText => LayoutMode switch
    {
        RoomLayoutMode.Focus => "重点演讲者",
        RoomLayoutMode.Grid => "网格分页",
        RoomLayoutMode.Split => "分屏分页",
        _ => "重点演讲者"
    };

    private DrawerKind _activeDrawer = DrawerKind.None;
    public DrawerKind ActiveDrawer
    {
        get => _activeDrawer;
        set
        {
            if (Set(ref _activeDrawer, value))
            {
                if (value == DrawerKind.Chat)
                {
                    _readChatCount = Messages.Count;
                    OnPropertyChanged(nameof(HasUnreadChat));
                    OnPropertyChanged(nameof(UnreadChatCount));
                }
                OnPropertyChanged(nameof(IsDrawerOpen));
                OnPropertyChanged(nameof(DrawerTitle));
            }
        }
    }

    public bool IsDrawerOpen => ActiveDrawer != DrawerKind.None;
    public string DrawerTitle => ActiveDrawer == DrawerKind.People ? $"参会成员 ({Participants.Count})" : "会议聊天";

    private string? _pinnedPeerId;
    public string? PinnedPeerId
    {
        get => _pinnedPeerId;
        set => Set(ref _pinnedPeerId, value);
    }

    private bool _isExpanded;
    public bool IsExpanded
    {
        get => _isExpanded;
        set => Set(ref _isExpanded, value);
    }

    private bool _isToolbarCollapsed;
    public bool IsToolbarCollapsed
    {
        get => _isToolbarCollapsed;
        set => Set(ref _isToolbarCollapsed, value);
    }

    private string _chatDraft = "";
    public string ChatDraft
    {
        get => _chatDraft;
        set => Set(ref _chatDraft, value.Length > 1000 ? value[..1000] : value);
    }

    public int UnreadChatCount => ActiveDrawer == DrawerKind.Chat ? 0 : Math.Max(0, Messages.Count - _readChatCount);
    public bool HasUnreadChat => UnreadChatCount > 0;

    public void ToggleDrawer(DrawerKind kind) =>
        ActiveDrawer = ActiveDrawer == kind ? DrawerKind.None : kind;

    private void CycleLayout() =>
        LayoutMode = LayoutMode switch
        {
            RoomLayoutMode.Focus => RoomLayoutMode.Grid,
            RoomLayoutMode.Grid => RoomLayoutMode.Split,
            _ => RoomLayoutMode.Focus
        };

    public void SaveHostSettings()
    {
        var saved = AppSettingsService.Load();
        saved.DisplayName = DisplayName;
        saved.LastInvite = Invite;
        saved.HostServerAddress = HostServerAddress;
        saved.HostAdminKey = HostAdminKey;
        saved.HostTitle = HostTitle;
        AppSettingsService.Save(saved);
    }

    public void RefreshFromService()
    {
        Participants.Clear();
        Participants.Add(new ParticipantItem
        {
            Id = "self",
            Name = $"{(string.IsNullOrWhiteSpace(_meeting.LocalName) ? DisplayName : _meeting.LocalName)}（我）",
            IsLocal = true,
            MicrophoneOn = _meeting.MicrophoneOn,
            CameraOn = _meeting.CameraOn,
            Sharing = _meeting.IsSharing,
            Recording = _meeting.IsRecording,
            CanHostControl = false,
            ColorIndex = 0
        });

        int idx = 1;
        foreach (var p in _meeting.Peers)
        {
            Participants.Add(new ParticipantItem
            {
                Id = p.Id,
                Name = p.Name,
                IsLocal = false,
                MicrophoneOn = p.MicrophoneOn,
                CameraOn = p.CameraOn,
                Sharing = p.Sharing,
                CanCrop = p.CanCrop,
                Recording = p.Recording,
                Speaking = p.Speaking,
                CanHostControl = _meeting.IsHost,
                ColorIndex = idx++
            });
        }

        if (_pinnedPeerId is not null && _pinnedPeerId != "self-screen" && Participants.All(p => p.Id != _pinnedPeerId))
        {
            _pinnedPeerId = null;
            _isExpanded = false;
        }

        while (Messages.Count < _meeting.Messages.Count)
            Messages.Add(_meeting.Messages[Messages.Count]);
        if (_meeting.Messages.Count == 0 && Messages.Count > 0)
        {
            Messages.Clear();
            _readChatCount = 0;
        }
        if (ActiveDrawer == DrawerKind.Chat)
            _readChatCount = Messages.Count;

        OnPropertyChanged(nameof(IsInMeeting));
        OnPropertyChanged(nameof(IsConnecting));
        OnPropertyChanged(nameof(IsHost));
        OnPropertyChanged(nameof(CanJoin));
        OnPropertyChanged(nameof(CanHostStart));
        OnPropertyChanged(nameof(MeetingTitle));
        OnPropertyChanged(nameof(Status));
        OnPropertyChanged(nameof(HasStatus));
        OnPropertyChanged(nameof(MicrophoneOn));
        OnPropertyChanged(nameof(CameraOn));
        OnPropertyChanged(nameof(IsSharing));
        OnPropertyChanged(nameof(IsRecording));
        OnPropertyChanged(nameof(ShareQuality));
        OnPropertyChanged(nameof(ShareQualityText));
        OnPropertyChanged(nameof(Rotation));
        OnPropertyChanged(nameof(RotationText));
        OnPropertyChanged(nameof(Mirrored));
        OnPropertyChanged(nameof(MirrorText));
        OnPropertyChanged(nameof(AnyRecording));
        OnPropertyChanged(nameof(HasUnreadChat));
        OnPropertyChanged(nameof(UnreadChatCount));
        OnPropertyChanged(nameof(DrawerTitle));
    }

    private async Task JoinAsync()
    {
        _meeting.IsHost = false;
        await _meeting.JoinAsync(Invite, DisplayName);
    }

    public async Task<string?> StartHostedMeetingAsync()
    {
        IsHostStarting = true;
        try
        {
            SaveHostSettings();
            var res = await HostMeetingService.StartOrAttachAsync(HostServerAddress, HostAdminKey, HostTitle);
            Invite = res.InviteUrl;
            _meeting.IsHost = true;
            _meeting.HostedServerAddress = HostServerAddress;
            _meeting.HostedAdminKey = HostAdminKey;
            _meeting.HostedMeetingId = res.MeetingId;
            CopyInvite();
            await _meeting.JoinAsync(res.InviteUrl, DisplayName);
            return null;
        }
        catch (Exception ex)
        {
            return ex.Message;
        }
        finally
        {
            IsHostStarting = false;
        }
    }

    private void SendChat()
    {
        if (string.IsNullOrWhiteSpace(ChatDraft)) return;
        _meeting.SendChat(ChatDraft);
        ChatDraft = "";
    }

    public void CopyInvite()
    {
        try
        {
            var raw = string.IsNullOrEmpty(_meeting.ActiveInviteRaw) ? Invite : _meeting.ActiveInviteRaw;
            if (string.IsNullOrWhiteSpace(raw)) return;
            var pkg = new DataPackage();
            pkg.SetText(raw);
            Clipboard.SetContent(pkg);
        }
        catch { }
    }
}

public sealed class RelayCommand(Action execute, Func<bool>? canExecute = null) : ICommand
{
    public event EventHandler? CanExecuteChanged;
    public bool CanExecute(object? parameter) => canExecute?.Invoke() ?? true;
    public void Execute(object? parameter) => execute();
    public void NotifyCanExecuteChanged() => CanExecuteChanged?.Invoke(this, EventArgs.Empty);
}

public sealed class AsyncRelayCommand(Func<Task> execute, Func<bool>? canExecute = null) : ICommand
{
    public event EventHandler? CanExecuteChanged;
    public bool CanExecute(object? parameter) => canExecute?.Invoke() ?? true;
    public async void Execute(object? parameter) => await execute();
    public void NotifyCanExecuteChanged() => CanExecuteChanged?.Invoke(this, EventArgs.Empty);
}
