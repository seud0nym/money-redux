# Installs the built MSI on a throwaway CI runner, over the latest release's if that is in server/target/released, starts
# the installed launcher in server mode on the default data folder, and checks that it answers with the launch options in
# effect; then checks its window (smoke-window.ps1). Prints pass or fail only.
$ErrorActionPreference = "Stop"

# It installs, and runs server mode (no account) on the default data folder: never on a PC that holds a book.
if ($env:CI -ne "true" -or (Test-Path (Join-Path $env:LOCALAPPDATA "MoneyRedux"))) {
    throw "FAIL: run only on a throwaway CI runner"
}

$msi = @(Get-ChildItem server/target/installer -Filter *.msi)
if ($msi.Count -ne 1) { throw "FAIL: expected one installer" }
$released = @(Get-ChildItem server/target/released -Filter *.msi -ErrorAction SilentlyContinue)
foreach ($package in $released + $msi) {
    $install = Start-Process msiexec -ArgumentList "/i", "`"$($package.FullName)`"", "/qn", "/norestart" -Wait -PassThru
    if ($install.ExitCode -ne 0) { throw "FAIL: msiexec exited with $($install.ExitCode)" }
}
# The upgrade code in packaging/windows/jpackage.args: the new installer must replace the old app, not sit beside it.
$upgradeCode = "{80D9FA91-31EF-4F6A-A3EA-05BFE8601495}"
$installed = (New-Object -ComObject WindowsInstaller.Installer).RelatedProducts($upgradeCode).Count
if ($installed -ne 1) { throw "FAIL: $installed versions of the app are installed" }

$exe = Join-Path $env:LOCALAPPDATA "MoneyReduxApp\Money Redux.exe"
if (-not (Test-Path $exe)) { throw "FAIL: the launcher is not where it should be installed" }

$port = 18080
$crash = Join-Path $env:LOCALAPPDATA "MoneyRedux\crash"
$app = Start-Process $exe -ArgumentList "--mode=server", "--host=127.0.0.1", "--port=$port" -PassThru
try {
    $ok = $false
    foreach ($i in 1..60) {
        try {
            $signIn = Invoke-RestMethod "http://127.0.0.1:$port/api/sign-in" -TimeoutSec 5
            if ($signIn.firstAccountNeeded) { $ok = $true; break }
        } catch { Start-Sleep -Seconds 1 }
    }
    if (-not $ok) { throw "FAIL: /api/sign-in did not answer" }
    $web = Invoke-WebRequest "http://127.0.0.1:$port/" -UseBasicParsing
    if ($web.Content -notmatch 'id="root"') { throw "FAIL: web UI not served" }
    if (-not (Test-Path $crash)) { throw "FAIL: no crash folder" }

    # The launcher must have expanded LOCALAPPDATA: ask the running JVM what it was started with.
    # The JVM lists the launcher's jar as its command.
    $jvm = (& jcmd -l | Select-String "money-redux.jar" | Select-Object -First 1)
    if (-not $jvm) { throw "FAIL: no running server JVM" }
    $line = ($jvm.Line -split ' ')[0]
    $flags = (& jcmd $line VM.command_line) -join "`n"
    $expected = "-XX:ErrorFile=$($env:LOCALAPPDATA)/MoneyRedux/crash/hs_err_pid"
    if (-not $flags.Contains($expected)) { throw "FAIL: the crash file option was not expanded" }
    if (-not $flags.Contains("-Xms128m")) { throw "FAIL: the heap floor is missing" }
    # AppWindow reads it to give the window the installed app's taskbar identity.
    if (-not $flags.Contains("-Djpackage.app-path=")) { throw "FAIL: the launcher does not say where it is" }
} finally {
    # The launcher runs the JVM in a child process: stop both.
    taskkill /PID $app.Id /T /F | Out-Null
}

& (Join-Path $PSScriptRoot "smoke-window.ps1") -Exe $exe

$remove = Start-Process msiexec -ArgumentList "/x", "`"$($msi[0].FullName)`"", "/qn", "/norestart" -Wait -PassThru
if ($remove.ExitCode -ne 0) { throw "FAIL: uninstall exited with $($remove.ExitCode)" }
if (Test-Path $exe) { throw "FAIL: uninstall left the launcher behind" }
if (-not (Test-Path $crash)) { throw "FAIL: uninstall removed the data folder" }
Write-Output "PASS: the installer installs an app that starts, and uninstalling keeps the data folder"
