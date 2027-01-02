using System.Collections.Concurrent;
using System.Net;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using NAudio.Wave;
using RunMeet.Windows.Models;
using SIPSorcery.Media;
using SIPSorcery.Net;
using SIPSorceryMedia.Abstractions;
using SIPSorceryMedia.Encoders;
using SIPSorceryMedia.Windows;

namespace RunMeet.Windows.Services;

public sealed class PeerState
{
    public string Id { get; }
    public string Name { get; }
    public bool MicrophoneOn { get; internal set; }
    public bool CameraOn { get; internal set; }
    public bool Sharing { get; internal set; }
    public bool CanCrop { get; internal set; }
    public bool Recording { get; internal set; }
    public bool Speaking { get; internal set; }
    public VideoFrameData? LatestFrame { get; internal set; }

    internal PeerState(string id, string name)
    {
        Id = id;
        Name = name;
    }
}

public sealed class MeetingService : IAsyncDisposable
{
    private ClientWebSocket? _socket;
    private CancellationTokenSource? _cts;
    private Invitation? _invitation;
    private RTCConfiguration _rtcConfig = new();
    private readonly ConcurrentDictionary<string, PeerSession> _peers = new();
    private readonly DesktopCaptureService _screenCapture = new();
    private readonly CameraCaptureService _cameraCapture = new();
    private readonly VpxVideoEncoder _cameraEncoder = new() { TargetKbps = 750 };
    private readonly object _cameraEncodeLock = new();

    private WindowsAudioEndPoint? _audioEndPoint;
    private string? _selectedCameraId;
    private int _selectedMicIndex = -1;

    public bool IsConnecting { get; private set; }
    public bool IsInMeeting => !string.IsNullOrEmpty(Title);
    public bool IsHost { get; set; }
    public string? HostedServerAddress { get; set; }
    public string? HostedAdminKey { get; set; }
    public string? HostedMeetingId { get; set; }
    public bool MicrophoneOn { get; private set; }
    public bool CameraOn { get; private set; }
    public bool IsRecording { get; private set; }
    public bool IsSharing => _screenCapture.IsActive;
    public ShareQuality ShareQuality => _screenCapture.Quality;
    public int Rotation { get; private set; }
    public bool Mirrored { get; private set; }
    public string Title { get; private set; } = "";
    public string Status { get; private set; } = "";
    public string LocalName { get; private set; } = "";
    public string ActiveInviteRaw => _invitation?.Raw ?? "";
    public string? ActiveCameraId => _selectedCameraId;
    public int ActiveMicIndex => _selectedMicIndex;
    public VideoFrameData? LocalPreviewFrame { get; private set; }
    public VideoFrameData? LocalScreenFrame { get; private set; }

    public IReadOnlyList<PeerState> Peers => _peers.Values.Select(p => p.State).ToList();
    public List<ChatMessageModel> Messages { get; } = new();

    public event EventHandler? StateChanged;
    public event Action<VideoFrameData>? LocalVideoFrameReceived;
    public event Action<VideoFrameData>? LocalScreenFrameReceived;
    public event Action<string, VideoFrameData>? RemoteVideoFrameReceived;
    public event Action<string, string>? HostControlRequested; // (action, fromName)

    public MeetingService()
    {
        _screenCapture.FrameCaptured += OnScreenFrameCaptured;
        _cameraCapture.FrameCaptured += OnCameraFrameCaptured;
    }

    private void NotifyStateChanged() => StateChanged?.Invoke(this, EventArgs.Empty);

    public static Task<List<CameraDeviceItem>> GetCameraDevicesAsync() =>
        CameraCaptureService.GetDevicesAsync();

    public static List<AudioDeviceItem> GetMicrophoneDevices()
    {
        var list = new List<AudioDeviceItem> { new(-1, "系统默认麦克风") };
        try
        {
            for (int i = 0; i < WaveInEvent.DeviceCount; i++)
            {
                var caps = WaveInEvent.GetCapabilities(i);
                var name = string.IsNullOrWhiteSpace(caps.ProductName) ? $"麦克风 {i + 1}" : caps.ProductName.Trim();
                list.Add(new AudioDeviceItem(i, name));
            }
        }
        catch { }
        return list;
    }

    public async Task SelectMicrophoneAsync(int deviceIndex)
    {
        _selectedMicIndex = deviceIndex;
        if (_audioEndPoint is not null)
        {
            var wasMicOn = MicrophoneOn;
            try { await _audioEndPoint.CloseAudio(); } catch { }
            try { await _audioEndPoint.CloseAudioSink(); } catch { }
            _audioEndPoint = null;
            if (wasMicOn)
            {
                EnsureAudioEndPoint();
                await _audioEndPoint!.ResumeAudio();
            }
        }
        NotifyStateChanged();
    }

    public void SendHostControl(string peerId, string action)
    {
        if (!_peers.TryGetValue(peerId, out var peer)) return;
        var msg = new JsonObject
        {
            ["control"] = action,
            ["from"] = LocalName
        }.ToJsonString();
        peer.SendDataChannelText(msg);
    }

    public void ToggleRecording()
    {
        IsRecording = !IsRecording;
        BroadcastMediaState();
        NotifyStateChanged();
    }

    public static List<DesktopSourceItem> GetDesktopSources(bool windowMode) =>
        DesktopCaptureService.EnumerateSources(windowMode);

    public void Rotate()
    {
        Rotation = (Rotation + 90) % 360;
        NotifyStateChanged();
    }

    public void ToggleMirror()
    {
        Mirrored = !Mirrored;
        NotifyStateChanged();
    }

    public void ClearStatus()
    {
        Status = "";
        NotifyStateChanged();
    }

    public async Task ToggleMicrophoneAsync()
    {
        try
        {
            if (!MicrophoneOn)
            {
                EnsureAudioEndPoint();
                await _audioEndPoint!.ResumeAudio();
                MicrophoneOn = true;
            }
            else
            {
                if (_audioEndPoint is not null) await _audioEndPoint.PauseAudio();
                MicrophoneOn = false;
            }
            BroadcastMediaState();
            NotifyStateChanged();
        }
        catch (Exception ex)
        {
            Status = $"麦克风操作失败：{ex.Message}";
            NotifyStateChanged();
        }
    }

    public async Task ToggleCameraAsync()
    {
        try
        {
            if (!CameraOn)
            {
                await _cameraCapture.StartAsync(_selectedCameraId);
                _selectedCameraId = _cameraCapture.ActiveDeviceId;
                CameraOn = true;
                Status = "";
            }
            else
            {
                await _cameraCapture.StopAsync();
                LocalPreviewFrame = null;
                CameraOn = false;
            }
            BroadcastMediaState();
            NotifyStateChanged();
        }
        catch (Exception ex)
        {
            CameraOn = false;
            Status = $"摄像头操作失败：{ex.Message}";
            NotifyStateChanged();
        }
    }

    public async Task SelectCameraAsync(string deviceId)
    {
        _selectedCameraId = deviceId;
        if (CameraOn)
        {
            try
            {
                await _cameraCapture.StartAsync(deviceId);
                _selectedCameraId = _cameraCapture.ActiveDeviceId;
            }
            catch (Exception ex)
            {
                Status = $"切换摄像头失败：{ex.Message}";
            }
        }
        NotifyStateChanged();
    }

    public void StartScreenShare(DesktopSourceItem source, ShareQuality quality)
    {
        try
        {
            _screenCapture.Start(source, quality);
            BroadcastMediaState();
            NotifyStateChanged();
        }
        catch (Exception ex)
        {
            Status = $"启动屏幕共享失败：{ex.Message}";
            NotifyStateChanged();
        }
    }

    public void StopScreenShare()
    {
        if (!_screenCapture.IsActive) return;
        _screenCapture.Stop();
        LocalScreenFrame = null;
        foreach (var peer in _peers.Values) peer.SetCrop(null);
        BroadcastMediaState();
        NotifyStateChanged();
    }

    public void SetShareQuality(ShareQuality quality)
    {
        _screenCapture.SetQuality(quality);
        foreach (var peer in _peers.Values) peer.UpdateBitrate();
        NotifyStateChanged();
    }

    public void SendChat(string text)
    {
        var trimmed = text.Trim();
        if (string.IsNullOrEmpty(trimmed)) return;
        var payload = new JsonObject { ["text"] = trimmed }.ToJsonString();
        foreach (var peer in _peers.Values) peer.SendDataChannelText(payload);
        Messages.Add(new ChatMessageModel(null, trimmed, DateTimeOffset.Now));
        NotifyStateChanged();
    }

    public void RequestPeerZoom(string peerId, JsonObject roiMessage)
    {
        if (_peers.TryGetValue(peerId, out var peer) && peer.State.CanCrop)
        {
            peer.SendDataChannelText(roiMessage.ToJsonString());
        }
    }

    public async Task JoinAsync(string rawInvite, string displayName)
    {
        var nick = displayName.Trim();
        if (string.IsNullOrEmpty(nick))
        {
            Status = "请填写显示名称";
            NotifyStateChanged();
            return;
        }
        if (!InviteParser.TryParse(rawInvite, out var invitation))
        {
            Status = "邀请不完整，请粘贴原链接或使用二维码";
            NotifyStateChanged();
            return;
        }

        // Preserve user's pre-join mic/camera choices!
        var keepMic = MicrophoneOn;
        var keepCam = CameraOn;

        await CloseMeetingSessionAsync(stopDevices: false);
        _invitation = invitation;
        LocalName = nick;
        IsConnecting = true;
        Status = "";
        NotifyStateChanged();

        var cts = new CancellationTokenSource();
        _cts = cts;

        var socket = new ClientWebSocket();
        socket.Options.SetRequestHeader("Authorization", $"Bearer {invitation.Token}");
        socket.Options.RemoteCertificateValidationCallback = (_, cert, _, _) =>
            cert is not null && ComputeSha256Hex(cert.GetRawCertData()) == invitation.Pin;
        _socket = socket;

        try
        {
            using var connectTimeout = CancellationTokenSource.CreateLinkedTokenSource(cts.Token);
            connectTimeout.CancelAfter(TimeSpan.FromSeconds(15));
            await socket.ConnectAsync(invitation.WebSocketUri, connectTimeout.Token);
            await SendSignalAsync(new JsonObject { ["name"] = nick }, cts.Token);
            if (keepMic) EnsureAudioEndPoint();
            _ = Task.Run(() => ReceiveLoopAsync(socket, cts.Token), cts.Token);
        }
        catch (OperationCanceledException)
        {
            if (_socket == socket) await CloseMeetingSessionAsync(stopDevices: false, reason: "");
        }
        catch
        {
            if (_socket == socket) await CloseMeetingSessionAsync(stopDevices: false, reason: "连接中断，请核对地址、邀请及证书");
        }
    }

    public Task LeaveAsync(string reason = "") => CloseMeetingSessionAsync(stopDevices: true, reason: reason);

    private async Task CloseMeetingSessionAsync(bool stopDevices, string reason = "")
    {
        var oldSocket = _socket;
        _socket = null;

        _cts?.Cancel();
        _cts?.Dispose();
        _cts = null;

        if (oldSocket is not null)
        {
            try
            {
                if (oldSocket.State == WebSocketState.Open)
                    await oldSocket.CloseAsync(WebSocketCloseStatus.NormalClosure, "leave", CancellationToken.None);
            }
            catch { }
            oldSocket.Dispose();
        }

        foreach (var kv in _peers)
        {
            if (_peers.TryRemove(kv.Key, out var peer))
                peer.Dispose();
        }

        Messages.Clear();
        _screenCapture.Stop();
        LocalScreenFrame = null;

        if (stopDevices)
        {
            if (MicrophoneOn && _audioEndPoint is not null)
            {
                try { await _audioEndPoint.PauseAudio(); } catch { }
            }
            if (CameraOn)
            {
                await _cameraCapture.StopAsync();
                LocalPreviewFrame = null;
            }
            MicrophoneOn = false;
            CameraOn = false;
        }

        Title = "";
        Status = reason;
        IsConnecting = false;
        NotifyStateChanged();
    }

    private async Task ReceiveLoopAsync(ClientWebSocket socket, CancellationToken ct)
    {
        var buffer = new byte[64 * 1024];
        try
        {
            while (socket.State == WebSocketState.Open && !ct.IsCancellationRequested)
            {
                using var ms = new MemoryStream();
                WebSocketReceiveResult result;
                do
                {
                    result = await socket.ReceiveAsync(buffer, ct);
                    if (result.MessageType == WebSocketMessageType.Close)
                    {
                        if (_socket == socket) await LeaveAsync("会议结束");
                        return;
                    }
                    ms.Write(buffer, 0, result.Count);
                } while (!result.EndOfMessage);

                var text = Encoding.UTF8.GetString(ms.ToArray());
                await HandleSignalMessageAsync(socket, text);
            }
        }
        catch (OperationCanceledException) { }
        catch
        {
            if (_socket == socket) await LeaveAsync("连接中断，请核对地址、邀请及证书");
        }
    }

    private async Task HandleSignalMessageAsync(ClientWebSocket socket, string text)
    {
        if (_socket != socket) return;
        try
        {
            var node = JsonNode.Parse(text)?.AsObject();
            if (node is null) return;

            var kind = node["kind"]?.GetValue<string>() ?? "";
            var id = node["id"]?.GetValue<string>() ?? "";

            switch (kind)
            {
                case "ready":
                    var iceServers = new List<RTCIceServer>();
                    if (node["ice"] is JsonArray iceArr)
                    {
                        foreach (var item in iceArr)
                        {
                            if (item is not JsonObject s) continue;
                            var urls = s["urls"]?.AsArray().Select(u => u?.GetValue<string>() ?? "").Where(u => !string.IsNullOrEmpty(u)).ToList();
                            if (urls is null || urls.Count == 0) continue;
                            iceServers.Add(new RTCIceServer
                            {
                                urls = string.Join(",", urls),
                                username = s["username"]?.GetValue<string>() ?? "",
                                credential = s["credential"]?.GetValue<string>() ?? ""
                            });
                        }
                    }
                    _rtcConfig = new RTCConfiguration { iceServers = iceServers };
                    Title = node["title"]?.GetValue<string>() ?? "RunMeet";
                    Status = "";
                    IsConnecting = false;
                    var saved = AppSettingsService.Load();
                    saved.DisplayName = LocalName;
                    saved.LastInvite = _invitation?.Raw ?? saved.LastInvite;
                    AppSettingsService.Save(saved);
                    NotifyStateChanged();
                    break;

                case "existing":
                case "new":
                    var name = node["name"]?.GetValue<string>() ?? "参会者";
                    var peer = new PeerSession(this, id, name, _rtcConfig);
                    if (_peers.TryGetValue(id, out var existing)) existing.Dispose();
                    _peers[id] = peer;
                    if (kind == "existing") await peer.CreateAndSendOfferAsync();
                    NotifyStateChanged();
                    break;

                case "left":
                    if (_peers.TryRemove(id, out var left)) left.Dispose();
                    BroadcastMediaState();
                    NotifyStateChanged();
                    break;

                default:
                    var from = node["from"]?.GetValue<string>();
                    var data = node["data"]?.AsObject();
                    if (!string.IsNullOrEmpty(from) && data is not null && _peers.TryGetValue(from, out var target))
                    {
                        await target.HandleSignalAsync(data);
                    }
                    break;
            }
        }
        catch (Exception ex)
        {
            Status = ex.Message;
            NotifyStateChanged();
        }
    }

    private void EnsureAudioEndPoint()
    {
        if (_audioEndPoint is not null) return;
        _audioEndPoint = new WindowsAudioEndPoint(new AudioEncoder(), audioOutDeviceIndex: -1, audioInDeviceIndex: _selectedMicIndex);
        _audioEndPoint.OnAudioSourceEncodedSample += (durationRtpUnits, sample) =>
        {
            if (!MicrophoneOn) return;
            foreach (var peer in _peers.Values) peer.SendAudio(durationRtpUnits, sample);
        };
        _ = _audioEndPoint.StartAudio();
        _ = _audioEndPoint.StartAudioSink();
    }

    private void OnCameraFrameCaptured(VideoFrameData frame)
    {
        LocalPreviewFrame = frame;
        LocalVideoFrameReceived?.Invoke(frame);

        if (!CameraOn || _screenCapture.IsActive || _peers.IsEmpty) return;
        lock (_cameraEncodeLock)
        {
            try
            {
                var scaled = DesktopCaptureService.DownscaleIfNeeded(frame, 1280, 720);
                var encoded = _cameraEncoder.EncodeVideo(scaled.Width, scaled.Height, scaled.BgraPixels,
                    VideoPixelFormatsEnum.Bgra, VideoCodecsEnum.VP8);
                if (encoded is { Length: > 0 })
                {
                    foreach (var peer in _peers.Values) peer.SendEncodedVideo(3000, encoded);
                }
            }
            catch { }
        }
    }

    private void OnScreenFrameCaptured(VideoFrameData frame, bool dirty)
    {
        if (!_screenCapture.IsActive) return;
        LocalScreenFrame = frame;
        LocalScreenFrameReceived?.Invoke(frame);
        foreach (var peer in _peers.Values)
        {
            peer.SendScreenFrame(frame);
        }
    }

    private string BuildMediaStateJson() => new JsonObject
    {
        ["media"] = new JsonArray(MicrophoneOn, CameraOn, _screenCapture.IsActive),
        ["canCrop"] = _screenCapture.IsActive,
        ["recording"] = IsRecording
    }.ToJsonString();

    private void BroadcastMediaState()
    {
        var json = BuildMediaStateJson();
        foreach (var peer in _peers.Values)
        {
            peer.SendDataChannelText(json);
            peer.UpdateBitrate();
        }
    }

    private async Task RelayAsync(string toPeerId, JsonObject data)
    {
        await SendSignalAsync(new JsonObject { ["to"] = toPeerId, ["data"] = data }, _cts?.Token ?? CancellationToken.None);
    }

    private async Task SendSignalAsync(JsonObject obj, CancellationToken ct)
    {
        var socket = _socket;
        if (socket?.State != WebSocketState.Open) return;
        var bytes = Encoding.UTF8.GetBytes(obj.ToJsonString());
        await socket.SendAsync(bytes, WebSocketMessageType.Text, true, ct);
    }

    private static string ComputeSha256Hex(byte[] data) =>
        Convert.ToHexString(SHA256.HashData(data)).ToLowerInvariant();

    public async ValueTask DisposeAsync()
    {
        await LeaveAsync();
        _screenCapture.Dispose();
        await _cameraCapture.DisposeAsync();
        lock (_cameraEncodeLock) { _cameraEncoder.Dispose(); }
        if (_audioEndPoint is not null)
        {
            try { await _audioEndPoint.CloseAudio(); } catch { }
            try { await _audioEndPoint.CloseAudioSink(); } catch { }
            _audioEndPoint = null;
        }
    }

    private sealed class PeerSession : IDisposable
    {
        private readonly MeetingService _owner;
        private readonly RTCPeerConnection _pc;
        private readonly RTCDataChannel _dc;
        private readonly VpxVideoEncoder _screenEncoder = new();
        private readonly VpxVideoEncoder _videoDecoder = new();
        private readonly object _encodeLock = new();
        private readonly List<RTCIceCandidateInit> _pendingCandidates = new();
        private CropRegion? _crop;
        private bool _remoteDescriptionSet;
        private bool _videoNegotiated;
        private bool _disposed;

        public PeerState State { get; }

        public PeerSession(MeetingService owner, string id, string name, RTCConfiguration config)
        {
            _owner = owner;
            State = new PeerState(id, name);

            _pc = new RTCPeerConnection(config);

            var audioFormats = new AudioEncoder().SupportedFormats;
            _pc.addTrack(new MediaStreamTrack(audioFormats, MediaStreamStatusEnum.SendRecv));

            // Lock to VP8 so Chrome/Android/Windows peers always match VpxVideoEncoder.
            var vp8Formats = _videoDecoder.SupportedFormats
                .Where(f => f.Codec == VideoCodecsEnum.VP8)
                .ToList();
            _pc.addTrack(new MediaStreamTrack(vp8Formats.Count > 0 ? vp8Formats : _videoDecoder.SupportedFormats,
                MediaStreamStatusEnum.SendRecv));

            _pc.OnVideoFormatsNegotiated += formats =>
            {
                _videoNegotiated = formats is { Count: > 0 };
                _screenEncoder.ForceKeyFrame();
            };

            _pc.OnAudioFormatsNegotiated += formats =>
            {
                if (formats is { Count: > 0 } && _owner._audioEndPoint is not null)
                {
                    _owner._audioEndPoint.SetAudioSourceFormat(formats[0]);
                    _owner._audioEndPoint.SetAudioSinkFormat(formats[0]);
                }
            };

            _dc = _pc.createDataChannel("room", new RTCDataChannelInit { negotiated = true, id = 0 }).Result;
            _dc.onopen += () => SendDataChannelText(_owner.BuildMediaStateJson());
            _dc.onmessage += OnDataChannelMessage;

            _pc.onicecandidate += candidate =>
            {
                if (candidate is null || string.IsNullOrEmpty(candidate.candidate)) return;
                var msg = new JsonObject
                {
                    ["candidate"] = new JsonObject
                    {
                        ["sdpMid"] = candidate.sdpMid ?? "0",
                        ["sdpMLineIndex"] = candidate.sdpMLineIndex,
                        ["candidate"] = candidate.candidate
                    }
                };
                _ = _owner.RelayAsync(State.Id, msg);
            };

            _pc.OnRtpPacketReceived += (IPEndPoint rep, SDPMediaTypesEnum media, RTPPacket rtpPkt) =>
            {
                if (media == SDPMediaTypesEnum.audio && _owner._audioEndPoint is not null)
                {
#pragma warning disable CS0618
                    _owner._audioEndPoint.GotAudioRtp(rep, rtpPkt.Header.SyncSource, rtpPkt.Header.SequenceNumber,
                        rtpPkt.Header.Timestamp, rtpPkt.Header.PayloadType, rtpPkt.Header.MarkerBit == 1, rtpPkt.Payload);
#pragma warning restore CS0618
                }
            };

            _pc.OnVideoFrameReceived += (IPEndPoint _, uint timestamp, byte[] frame, VideoFormat format) =>
            {
                if (_disposed) return;
                try
                {
                    foreach (var decoded in _videoDecoder.DecodeVideo(frame, VideoPixelFormatsEnum.Bgra, format.Codec))
                    {
                        if (decoded.Sample is { Length: > 0 })
                        {
                            var vf = new VideoFrameData((int)decoded.Width, (int)decoded.Height, decoded.Sample, DateTimeOffset.UtcNow.Ticks);
                            State.LatestFrame = vf;
                            _owner.RemoteVideoFrameReceived?.Invoke(State.Id, vf);
                        }
                    }
                }
                catch { }
            };

            UpdateBitrate();
        }

        public async Task CreateAndSendOfferAsync()
        {
            var offer = _pc.createOffer();
            await _pc.setLocalDescription(offer);
            await _owner.RelayAsync(State.Id, new JsonObject
            {
                ["sdp"] = new JsonObject
                {
                    ["type"] = "offer",
                    ["sdp"] = offer.sdp
                }
            });
        }

        public async Task HandleSignalAsync(JsonObject data)
        {
            if (data["candidate"] is JsonObject candObj)
            {
                var init = new RTCIceCandidateInit
                {
                    sdpMid = candObj["sdpMid"]?.GetValue<string>(),
                    sdpMLineIndex = (ushort)(candObj["sdpMLineIndex"]?.GetValue<int>() ?? 0),
                    candidate = candObj["candidate"]?.GetValue<string>()
                };
                if (_remoteDescriptionSet) _pc.addIceCandidate(init);
                else _pendingCandidates.Add(init);
            }

            if (data["sdp"] is JsonObject sdpObj)
            {
                var typeStr = (sdpObj["type"]?.GetValue<string>() ?? "offer").ToLowerInvariant();
                var sdpStr = sdpObj["sdp"]?.GetValue<string>() ?? "";
                var sdpType = typeStr == "answer" ? RTCSdpType.answer : RTCSdpType.offer;
                var result = _pc.setRemoteDescription(new RTCSessionDescriptionInit { type = sdpType, sdp = sdpStr });
                if (result == SetDescriptionResultEnum.OK)
                {
                    _remoteDescriptionSet = true;
                    foreach (var c in _pendingCandidates) _pc.addIceCandidate(c);
                    _pendingCandidates.Clear();

                    if (sdpType == RTCSdpType.offer)
                    {
                        var answer = _pc.createAnswer();
                        await _pc.setLocalDescription(answer);
                        await _owner.RelayAsync(State.Id, new JsonObject
                        {
                            ["sdp"] = new JsonObject
                            {
                                ["type"] = "answer",
                                ["sdp"] = answer.sdp
                            }
                        });
                    }
                }
            }
        }

        public void SetCrop(CropRegion? region)
        {
            _crop = region;
            _screenEncoder.ForceKeyFrame();
        }

        public void UpdateBitrate()
        {
            var peerCount = Math.Max(1, _owner._peers.Count);
            var targetBps = Math.Min(_owner.ShareQuality.MaxBitrateBps(), 10_000_000 / peerCount);
            _screenEncoder.TargetKbps = (uint)Math.Max(200, targetBps / 1000);
        }

        public void SendAudio(uint durationRtpUnits, byte[] encodedSample)
        {
            if (_disposed) return;
            try { _pc.SendAudio(durationRtpUnits, encodedSample); } catch { }
        }

        public void SendEncodedVideo(uint durationRtpUnits, byte[] encodedSample)
        {
            if (_disposed || !_videoNegotiated) return;
            try { _pc.SendVideo(durationRtpUnits, encodedSample); } catch { }
        }

        public void SendScreenFrame(VideoFrameData frame)
        {
            if (_disposed || !_videoNegotiated) return;
            lock (_encodeLock)
            {
                if (_disposed) return;
                try
                {
                    var cropped = DesktopCaptureService.CropBgra(frame, _crop);
                    if (cropped is null) return;
                    var encoded = _screenEncoder.EncodeVideo(cropped.Width, cropped.Height, cropped.BgraPixels, VideoPixelFormatsEnum.Bgra, VideoCodecsEnum.VP8);
                    if (encoded is { Length: > 0 })
                    {
                        var durationRtp = (uint)(90000 / Math.Max(1, _owner.ShareQuality.Fps()));
                        _pc.SendVideo(durationRtp, encoded);
                    }
                }
                catch { }
            }
        }

        public void SendDataChannelText(string text)
        {
            if (_disposed) return;
            try
            {
                if (_dc.readyState == RTCDataChannelState.open)
                    _dc.send(text);
            }
            catch { }
        }

        private void OnDataChannelMessage(RTCDataChannel dc, DataChannelPayloadProtocols protocol, byte[] data)
        {
            if (_disposed) return;
            try
            {
                var text = Encoding.UTF8.GetString(data);
                var msg = JsonNode.Parse(text)?.AsObject();
                if (msg is null) return;

                if (msg["media"] is JsonArray mediaArr)
                {
                    State.MicrophoneOn = mediaArr.Count > 0 && (mediaArr[0]?.GetValue<bool>() ?? false);
                    State.CameraOn = mediaArr.Count > 1 && (mediaArr[1]?.GetValue<bool>() ?? false);
                    State.Sharing = mediaArr.Count > 2 && (mediaArr[2]?.GetValue<bool>() ?? false);
                    State.CanCrop = State.Sharing && (msg["canCrop"]?.GetValue<bool>() ?? false);
                    State.Recording = msg["recording"]?.GetValue<bool>() ?? false;
                    _owner.NotifyStateChanged();
                }

                if (msg.ContainsKey("text"))
                {
                    var chatText = msg["text"]?.GetValue<string>() ?? "";
                    _owner.Messages.Add(new ChatMessageModel(State.Name, chatText, DateTimeOffset.Now));
                    _owner.NotifyStateChanged();
                }

                if (msg.ContainsKey("roi") && _owner._screenCapture.IsActive)
                {
                    if (CropRegion.TryParse(msg["roi"], out var region))
                    {
                        SetCrop(region);
                    }
                }

                if (msg["control"] is JsonValue ctrlVal)
                {
                    var action = ctrlVal.GetValue<string>();
                    var from = msg["from"]?.GetValue<string>() ?? State.Name;
                    _owner.HostControlRequested?.Invoke(action, from);
                }
            }
            catch { }
        }

        public void Dispose()
        {
            if (_disposed) return;
            _disposed = true;
            try { _dc.close(); } catch { }
            try { _pc.Close("leave"); _pc.Dispose(); } catch { }
            lock (_encodeLock)
            {
                _screenEncoder.Dispose();
                _videoDecoder.Dispose();
            }
        }
    }
}
