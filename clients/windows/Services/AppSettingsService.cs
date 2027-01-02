using System.Text.Json;
using Microsoft.Win32;

namespace RunMeet.Windows.Services;

public sealed class AppSettings
{
    public string DisplayName { get; set; } = "";
    public string LastInvite { get; set; } = "";
    public string HostServerAddress { get; set; } = "127.0.0.1:8443";
    public string HostAdminKey { get; set; } = "";
    public string HostTitle { get; set; } = "即时会议";
}

public static class AppSettingsService
{
    private static readonly string SettingsDir = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "RunMeet");
    private static readonly string SettingsPath = Path.Combine(SettingsDir, "settings.json");

    public static AppSettings Load()
    {
        try
        {
            if (File.Exists(SettingsPath))
            {
                var json = File.ReadAllText(SettingsPath);
                return JsonSerializer.Deserialize<AppSettings>(json) ?? new AppSettings();
            }
        }
        catch { }
        return new AppSettings();
    }

    public static void Save(AppSettings settings)
    {
        try
        {
            Directory.CreateDirectory(SettingsDir);
            File.WriteAllText(SettingsPath, JsonSerializer.Serialize(settings));
        }
        catch { }
    }

    public static void RegisterProtocol()
    {
        var exe = Environment.ProcessPath;
        if (string.IsNullOrWhiteSpace(exe)) return;

        using var key = Registry.CurrentUser.CreateSubKey(@"Software\Classes\runmeet");
        key.SetValue("", "URL:RunMeet");
        key.SetValue("URL Protocol", "");

        using var cmd = Registry.CurrentUser.CreateSubKey(@"Software\Classes\runmeet\shell\open\command");
        cmd.SetValue("", $"\"{exe}\" -- \"%1\"");
    }
}
