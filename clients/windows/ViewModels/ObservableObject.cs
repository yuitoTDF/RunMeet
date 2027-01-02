using System.ComponentModel;
using System.Runtime.CompilerServices;

namespace RunMeet.Windows.ViewModels;

public abstract class ObservableObject : INotifyPropertyChanged
{
    public event PropertyChangedEventHandler? PropertyChanged;
    protected bool Set<T>(ref T field, T value, [CallerMemberName] string? name = null)
    {
        if (EqualityComparer<T>.Default.Equals(field, value)) return false;
        field = value; OnPropertyChanged(name); return true;
    }
    protected void OnPropertyChanged([CallerMemberName] string? name = null) => PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(name));
}

public sealed class ParticipantViewModel : ObservableObject
{
    public ParticipantViewModel(string name, bool isLocal = false) { Name = name; IsLocal = isLocal; }
    public string Name { get; }
    public bool IsLocal { get; }
    private bool _microphoneOn;
    public bool MicrophoneOn { get => _microphoneOn; set => Set(ref _microphoneOn, value); }
    private bool _cameraOn;
    public bool CameraOn { get => _cameraOn; set => Set(ref _cameraOn, value); }
}
