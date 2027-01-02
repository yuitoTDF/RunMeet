$ErrorActionPreference = 'Stop'
Push-Location (Split-Path (Split-Path $PSScriptRoot))
try {
    $version = (Get-Content VERSION -Raw).Trim()
    $stage = Join-Path $PSScriptRoot "bin/package-$([guid]::NewGuid())"
    $image = Join-Path $stage 'RunMeet'

    dotnet publish clients/windows/RunMeet.Windows.csproj -c Release -p:Platform=x64 -o $image
    if ($LASTEXITCODE) { throw 'WinUI 3 publish failed' }

    $log = Join-Path $stage 'smoke.log'
    $errLog = Join-Path $stage 'errors.log'
    $env:RUNMEET_SMOKE_RESULT = Join-Path $stage 'startup.txt'
    $proc = Start-Process "$image\RunMeet.exe" -ArgumentList '--smoke-test' -PassThru `
        -RedirectStandardOutput $log -RedirectStandardError $errLog
    $null = $proc.Handle
    if (!$proc.WaitForExit(60000)) {
        $proc.Kill()
        Get-Content $errLog -ErrorAction SilentlyContinue
        throw 'RunMeet startup timed out'
    }
    $proc.WaitForExit()
    if ($proc.ExitCode -ne 0) {
        Get-Content $log, $errLog -ErrorAction SilentlyContinue
        throw "Startup failed: $($proc.ExitCode)"
    }
    if ((Get-Content $env:RUNMEET_SMOKE_RESULT -Raw) -ne 'WinUI3 and WebRTC ready') {
        throw 'Startup check failed'
    }

    New-Item -ItemType Directory -Path dist/windows -Force | Out-Null

    # 1. Portable ZIP
    $zipPath = 'dist/windows/runmeet-windows.zip'
    Compress-Archive $image $zipPath -Force
    Get-FileHash $zipPath

    # 2. Native MSI Installer (WiX v6)
    $publishDirWithSlash = ($image.TrimEnd('\') + '\')
    $msiOutDir = Join-Path $stage 'msi'
    dotnet build clients/windows/Installer/RunMeet.Installer.wixproj -c Release `
        "-p:PublishDir=$publishDirWithSlash" `
        "-p:AppVersion=$version" `
        -o $msiOutDir
    if ($LASTEXITCODE) { throw 'WiX MSI build failed' }

    $builtMsi = Get-ChildItem $msiOutDir -Filter '*.msi' | Select-Object -First 1
    if (!$builtMsi) { throw 'MSI output not found' }
    $msiDest = "dist/windows/RunMeet-$version-win-x64.msi"
    Copy-Item $builtMsi.FullName $msiDest -Force
    Get-FileHash $msiDest

    Remove-Item -Recurse -Force $stage
} finally {
    Remove-Item Env:RUNMEET_SMOKE_RESULT -ErrorAction SilentlyContinue
    Pop-Location
}
