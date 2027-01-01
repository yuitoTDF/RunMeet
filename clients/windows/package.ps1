$ErrorActionPreference = 'Stop'
Push-Location (Split-Path (Split-Path $PSScriptRoot))
try {
    $version = (Get-Content VERSION -Raw).Trim()
    $stage = Join-Path $PSScriptRoot "build/package-$([guid]::NewGuid())"
    $image = Join-Path $stage 'RunMeet'
    & .\clients\gradlew.bat -p clients/windows bundle
    if ($LASTEXITCODE) { throw 'Windows compilation failed' }

    & "$env:JAVA_HOME\bin\jpackage.exe" --type app-image --name RunMeet `
        --input clients/windows/build/bundle --main-jar RunMeet.jar --main-class dev.runmeet.MainKt `
        --dest $stage --icon clients/windows/src/main/resources/runmeet.ico --app-version $version `
        --add-modules java.se,jdk.unsupported,jdk.crypto.ec,jdk.charsets,jdk.localedata `
        --java-options '-Dfile.encoding=UTF-8'
    if ($LASTEXITCODE) { throw 'jpackage failed' }

    $log = Join-Path $stage 'smoke.log'
    $errLog = Join-Path $stage 'errors.log'
    $env:RUNMEET_SMOKE_RESULT = Join-Path $stage 'startup.txt'
    $proc = Start-Process "$image\RunMeet.exe" -ArgumentList '--smoke-test' -PassThru `
        -RedirectStandardOutput $log -RedirectStandardError $errLog
    $null = $proc.Handle
    if (!$proc.WaitForExit(60000)) {
        $proc.Kill()
        Get-Content $errLog
        throw 'RunMeet startup timed out'
    }
    $proc.WaitForExit()
    Get-Content $log, $errLog
    if ($proc.ExitCode -ne 0) { throw "Startup failed: $($proc.ExitCode)" }
    if ((Get-Content $env:RUNMEET_SMOKE_RESULT -Raw) -ne 'Compose and WebRTC ready') { throw 'Startup check failed' }
    New-Item -ItemType Directory -Path dist/windows -Force | Out-Null
    Compress-Archive $image dist/windows/runmeet-windows.zip -Force
    Get-FileHash dist/windows/runmeet-windows.zip
    Remove-Item -Recurse -Force $stage
} finally {
    Remove-Item Env:RUNMEET_SMOKE_RESULT -ErrorAction SilentlyContinue
    Pop-Location
}
