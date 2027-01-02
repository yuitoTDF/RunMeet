using System.Diagnostics;
using System.Runtime.InteropServices.WindowsRuntime;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using RunMeet.Windows.Models;
using Windows.Foundation;

namespace RunMeet.Windows.Controls;

/// <summary>
/// High-performance WinUI 3 video surface backed by WriteableBitmap with rotation,
/// horizontal mirror, and true 1:1 native-clarity ShareZoom (exact port of ShareZoom.kt).
/// When zoomed in, requests cropped native-resolution frames via ROI DataChannel and switches
/// the layer transform to 1:1 once the cropped frame arrives so zoomed regions stay razor sharp.
/// </summary>
public sealed class VideoSurface : Grid
{
    private readonly Image _previewImage;
    private readonly Image _image;
    private readonly CompositeTransform _previewTransform;
    private readonly CompositeTransform _transform;
    private WriteableBitmap? _bitmap;
    private WriteableBitmap? _previewBitmap;
    private int _bitmapWidth;
    private int _bitmapHeight;

    private Viewport _targetViewport = new(0f, 0f, 1f);
    private Viewport _receivedViewport = new(0f, 0f, 1f);
    private Viewport? _pendingViewport;
    private long _previousSize;
    private long _requestedAtTicks;
    private bool _isDragging;
    private Point _lastPointerPos;
    private bool _mirrored;
    private int _rotationDegrees;
    private CancellationTokenSource? _roiDebounceCts;

    public bool EnableZoom { get; set; }
    public bool CanCrop { get; set; }
    public event Action<JsonObject>? RoiRequested;

    public Stretch VideoStretch
    {
        get => _image.Stretch;
        set
        {
            _image.Stretch = value;
            _previewImage.Stretch = value;
        }
    }

    public VideoSurface()
    {
        Background = new SolidColorBrush(global::Windows.UI.Color.FromArgb(0, 0, 0, 0));
        Clip = new RectangleGeometry();
        SizeChanged += (_, e) =>
        {
            Clip = new RectangleGeometry { Rect = new Rect(0, 0, e.NewSize.Width, e.NewSize.Height) };
            ApplyViewportTransform();
        };

        _previewTransform = new CompositeTransform();
        _previewImage = new Image
        {
            Stretch = Stretch.Uniform,
            RenderTransformOrigin = new Point(0, 0),
            RenderTransform = _previewTransform,
            Visibility = Visibility.Collapsed
        };

        _transform = new CompositeTransform();
        _image = new Image
        {
            Stretch = Stretch.Uniform,
            RenderTransformOrigin = new Point(0.5, 0.5),
            RenderTransform = _transform
        };

        Children.Add(_previewImage);
        Children.Add(_image);

        PointerWheelChanged += OnPointerWheelChanged;
        PointerPressed += OnPointerPressed;
        PointerMoved += OnPointerMoved;
        PointerReleased += OnPointerReleased;
        DoubleTapped += OnDoubleTapped;
    }

    public void UpdateFrame(VideoFrameData frame)
    {
        if (frame.Width <= 0 || frame.Height <= 0 || frame.BgraPixels.Length < frame.Width * frame.Height * 4)
            return;

        if (EnableZoom && CanCrop)
        {
            var sizeKey = ((long)frame.Width << 32) | (uint)frame.Height;
            var changed = sizeKey != _previousSize;
            _previousSize = sizeKey;

            var elapsedMs = (Stopwatch.GetTimestamp() - _requestedAtTicks) * 1000.0 / Stopwatch.Frequency;
            if (_pendingViewport.HasValue && (changed || elapsedMs >= 700.0))
            {
                _receivedViewport = _pendingViewport.Value;
                _pendingViewport = null;
                ApplyViewportTransform();
                // If user moved again while waiting, immediately queue the next ROI step.
                if (_targetViewport != _receivedViewport)
                    ScheduleRoiSync();
            }
        }

        if (_bitmap is null || _bitmapWidth != frame.Width || _bitmapHeight != frame.Height)
        {
            _bitmap = new WriteableBitmap(frame.Width, frame.Height);
            _bitmapWidth = frame.Width;
            _bitmapHeight = frame.Height;
            _image.Source = _bitmap;
        }

        using var stream = _bitmap.PixelBuffer.AsStream();
        stream.Write(frame.BgraPixels, 0, frame.Width * frame.Height * 4);
        _bitmap.Invalidate();
    }

    public void Clear()
    {
        _bitmap = null;
        _previewBitmap = null;
        _bitmapWidth = 0;
        _bitmapHeight = 0;
        _previousSize = 0;
        _image.Source = null;
        _previewImage.Source = null;
        _previewImage.Visibility = Visibility.Collapsed;
        ResetZoom(notify: false);
    }

    public void SetOrientation(int rotationDegrees, bool mirrored)
    {
        _rotationDegrees = rotationDegrees;
        _mirrored = mirrored;
        ApplyViewportTransform();
    }

    private void ApplyViewportTransform()
    {
        _transform.Rotation = _rotationDegrees;
        var w = ActualWidth;
        var h = ActualHeight;

        if (!EnableZoom || (_targetViewport.Scale <= 1.001f && _receivedViewport.Scale <= 1.001f))
        {
            _image.RenderTransformOrigin = new Point(0.5, 0.5);
            _transform.ScaleX = _mirrored ? -1.0 : 1.0;
            _transform.ScaleY = 1.0;
            _transform.TranslateX = 0;
            _transform.TranslateY = 0;
            _previewImage.Visibility = Visibility.Collapsed;
            return;
        }

        // Exact ShareZoom.kt layer math: once sender sends the cropped frame (_receivedViewport == _targetViewport),
        // relativeScale becomes 1.0 and translation becomes 0 -> 1:1 native pixel clarity!
        var view = _targetViewport;
        var src = CanCrop ? _receivedViewport : new Viewport(0f, 0f, 1f);
        var relScale = view.Scale / src.Scale;

        _image.RenderTransformOrigin = new Point(0, 0);
        _transform.ScaleX = relScale;
        _transform.ScaleY = relScale;
        _transform.TranslateX = (src.Left - view.Left) * view.Scale * w;
        _transform.TranslateY = (src.Top - view.Top) * view.Scale * h;

        if (CanCrop && _receivedViewport.Scale > 1.001f && _previewBitmap is not null)
        {
            _previewImage.Visibility = Visibility.Visible;
            _previewTransform.ScaleX = view.Scale;
            _previewTransform.ScaleY = view.Scale;
            _previewTransform.TranslateX = -view.Left * view.Scale * w;
            _previewTransform.TranslateY = -view.Top * view.Scale * h;
        }
        else
        {
            _previewImage.Visibility = Visibility.Collapsed;
        }
    }

    public void ResetZoom(bool notify = true)
    {
        _targetViewport = new Viewport(0f, 0f, 1f);
        _receivedViewport = new Viewport(0f, 0f, 1f);
        _pendingViewport = null;
        ApplyViewportTransform();
        if (notify && CanCrop)
        {
            RoiRequested?.Invoke(new Viewport(0f, 0f, 1f).ToRoiMessage());
        }
    }

    private void OnPointerWheelChanged(object sender, PointerRoutedEventArgs e)
    {
        if (!EnableZoom || ActualWidth <= 0 || ActualHeight <= 0) return;
        var point = e.GetCurrentPoint(this);
        var delta = point.Properties.MouseWheelDelta;
        if (delta == 0) return;
        var factor = MathF.Pow(1.18f, delta / 120f);
        if (delta < 0 && _targetViewport.Scale <= 1.001f) return;

        var fx = (float)(point.Position.X / ActualWidth);
        var fy = (float)(point.Position.Y / ActualHeight);
        _targetViewport = _targetViewport.Move(fx, fy, 0f, 0f, factor);
        ApplyViewportTransform();
        ScheduleRoiSync();
        e.Handled = true;
    }

    private void OnPointerPressed(object sender, PointerRoutedEventArgs e)
    {
        if (!EnableZoom || _targetViewport.Scale <= 1.001f) return;
        _isDragging = true;
        _lastPointerPos = e.GetCurrentPoint(this).Position;
        CapturePointer(e.Pointer);
        e.Handled = true;
    }

    private void OnPointerMoved(object sender, PointerRoutedEventArgs e)
    {
        if (!_isDragging || !EnableZoom || ActualWidth <= 0 || ActualHeight <= 0) return;
        var pos = e.GetCurrentPoint(this).Position;
        var dx = (float)((pos.X - _lastPointerPos.X) / ActualWidth);
        var dy = (float)((pos.Y - _lastPointerPos.Y) / ActualHeight);
        _lastPointerPos = pos;

        _targetViewport = _targetViewport.Move((float)(pos.X / ActualWidth), (float)(pos.Y / ActualHeight), dx, dy, 1f);
        ApplyViewportTransform();
        ScheduleRoiSync();
        e.Handled = true;
    }

    private void OnPointerReleased(object sender, PointerRoutedEventArgs e)
    {
        if (!_isDragging) return;
        _isDragging = false;
        ReleasePointerCapture(e.Pointer);
        e.Handled = true;
    }

    private void OnDoubleTapped(object sender, DoubleTappedRoutedEventArgs e)
    {
        if (!EnableZoom || ActualWidth <= 0 || ActualHeight <= 0) return;
        if (_targetViewport.Scale > 1.001f)
        {
            ResetZoom();
        }
        else
        {
            var pt = e.GetPosition(this);
            _targetViewport = new Viewport(0f, 0f, 1f).Move((float)(pt.X / ActualWidth), (float)(pt.Y / ActualHeight), 0f, 0f, 2f);
            ApplyViewportTransform();
            ScheduleRoiSync();
        }
        e.Handled = true;
    }

    private void ScheduleRoiSync()
    {
        if (!CanCrop || _pendingViewport.HasValue || _targetViewport == _receivedViewport || _previousSize == 0)
            return;

        _roiDebounceCts?.Cancel();
        _roiDebounceCts?.Dispose();
        var cts = new CancellationTokenSource();
        _roiDebounceCts = cts;

        // Always pass through full frame between crops (matching ShareZoom.kt).
        var next = _receivedViewport.Scale > 1.001f ? new Viewport(0f, 0f, 1f) : _targetViewport;
        var delayMs = next.Scale > 1.001f ? 160 : 0;

        _ = Task.Run(async () =>
        {
            try
            {
                if (delayMs > 0) await Task.Delay(delayMs, cts.Token);
                DispatcherQueue.TryEnqueue(() =>
                {
                    if (cts.IsCancellationRequested) return;
                    if (next.Scale > 1.001f && _bitmap is not null)
                    {
                        _previewBitmap = _bitmap;
                        _previewImage.Source = _previewBitmap;
                    }
                    _requestedAtTicks = Stopwatch.GetTimestamp();
                    _pendingViewport = next;
                    RoiRequested?.Invoke(next.ToRoiMessage());
                });
            }
            catch (OperationCanceledException) { }
        });
    }
}
