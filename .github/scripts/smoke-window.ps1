# Opens the installed app's window in Edge on a throwaway CI runner and checks what a user sees on the taskbar: the
# window has the shortcuts' taskbar identity, and launching again brings it forward instead of opening another. Called by
# smoke-installer.ps1 while the app is installed. It also has the app show the system's file dialog, and checks that it
# belongs to the window and gives back what is chosen. Prints pass or fail and counts only, never a window title or a path.
param([Parameter(Mandatory)][string]$Exe)
$ErrorActionPreference = "Stop"
if ($env:CI -ne "true" -or $env:GITHUB_ACTIONS -ne "true") { throw "FAIL: run only on a throwaway CI runner" }

$appId = "MoneyRedux.MoneyRedux"

# An own look at the windows, so that the app's code is not checked with itself.
Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Text;

public static class Desk {
    delegate bool EnumProc(IntPtr window, IntPtr arg);
    [DllImport("user32.dll")] static extern bool EnumWindows(EnumProc proc, IntPtr arg);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetWindowText(IntPtr w, StringBuilder s, int n);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetClassName(IntPtr w, StringBuilder s, int n);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr w);
    [DllImport("user32.dll")] public static extern bool IsIconic(IntPtr w);
    [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr w, int command);
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern bool PostMessage(IntPtr w, uint message, IntPtr a, IntPtr b);
    [DllImport("user32.dll")] public static extern bool IsWindowEnabled(IntPtr w);
    [DllImport("user32.dll")] static extern IntPtr GetWindow(IntPtr w, uint which);
    [DllImport("shell32.dll")] static extern int SHGetPropertyStoreForWindow(
        IntPtr w, ref Guid id, [MarshalAs(UnmanagedType.Interface)] out IPropertyStore store);
    [DllImport("ole32.dll")] static extern int PropVariantClear(ref PropVariant value);

    [StructLayout(LayoutKind.Sequential, Pack = 4)] struct PropertyKey { public Guid Set; public int Id; }
    [StructLayout(LayoutKind.Sequential)] struct PropVariant { public ushort Type; ushort a, b, c; public IntPtr Value; IntPtr d; }

    [ComImport, Guid("886d8eeb-8cf2-4446-8d02-cdba1dbdcf99"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IPropertyStore {
        [PreserveSig] int GetCount(out uint count);
        [PreserveSig] int GetAt(uint index, out PropertyKey key);
        [PreserveSig] int GetValue(ref PropertyKey key, out PropVariant value);
        [PreserveSig] int SetValue(ref PropertyKey key, ref PropVariant value);
        [PreserveSig] int Commit();
    }

    public static IntPtr[] AppWindows() {
        var found = new List<IntPtr>();
        EnumWindows((w, arg) => {
            var text = new StringBuilder(64);
            var type = new StringBuilder(64);
            GetWindowText(w, text, 64);
            GetClassName(w, type, 64);
            if (IsWindowVisible(w) && text.ToString() == "Money Redux" && type.ToString() == "Chrome_WidgetWin_1") found.Add(w);
            return true;
        }, IntPtr.Zero);
        return found.ToArray();
    }

    // The dialogs that belong to this window, though they are another process's. 4: GW_OWNER.
    public static IntPtr[] DialogsOf(IntPtr owner) {
        var found = new List<IntPtr>();
        EnumWindows((w, arg) => {
            var type = new StringBuilder(64);
            GetClassName(w, type, 64);
            if (IsWindowVisible(w) && type.ToString() == "#32770" && GetWindow(w, 4) == owner) found.Add(w);
            return true;
        }, IntPtr.Zero);
        return found.ToArray();
    }

    // 2: relaunch command, 5: AppUserModelID.
    public static string AppUserModel(IntPtr w, int id) {
        var iid = new Guid("886d8eeb-8cf2-4446-8d02-cdba1dbdcf99");
        IPropertyStore store;
        if (SHGetPropertyStoreForWindow(w, ref iid, out store) < 0) return null;
        var key = new PropertyKey { Set = new Guid("9f4c2855-9f79-4b39-a8d0-e1d42de1d5f3"), Id = id };
        PropVariant value;
        if (store.GetValue(ref key, out value) < 0) return null;
        try { return value.Type == 31 ? Marshal.PtrToStringUni(value.Value) : null; }
        finally { PropVariantClear(ref value); Marshal.ReleaseComObject(store); }
    }
}
'@

function Wait-Until([string]$What, [int]$Seconds, [scriptblock]$Condition) {
    $end = (Get-Date).AddSeconds($Seconds)
    while (-not (& $Condition)) {
        if ((Get-Date) -gt $end) { throw "FAIL: $What" }
        Start-Sleep -Milliseconds 200
    }
}

# Launches again and waits for that launch to finish; the running server is untouched.
function Invoke-SecondLaunch([string[]]$Arguments = @()) {
    $start = @{ FilePath = $Exe; PassThru = $true }
    if ($Arguments) { $start.ArgumentList = $Arguments }
    $launch = Start-Process @start
    if (-not $launch.WaitForExit(60000)) { throw "FAIL: a second launch did not finish" }
}

# The running app, as its own window calls it. Its token is never printed.
function Connect-App {
    $file = Join-Path $env:LOCALAPPDATA "MoneyRedux\money-redux.lock"
    try { $stream = [IO.File]::Open($file, "Open", "Read", "ReadWrite, Delete") }
    catch { throw "FAIL: the app's lock file cannot be read" }
    try { $lines = (New-Object IO.StreamReader($stream)).ReadToEnd() -split "\r?\n" } finally { $stream.Dispose() }
    $lock = @{}
    foreach ($line in $lines) { if ($line -match "^(\w+)=(.*)$") { $lock[$Matches[1]] = $Matches[2] } }
    $script:base = "http://127.0.0.1:$($lock.port)"
    $script:session = New-Object Microsoft.PowerShell.Commands.WebRequestSession
    $cookie = New-Object Net.Cookie("mr_token_$($lock.port)", $lock.token, "/", "127.0.0.1")
    $script:session.Cookies.Add($cookie)
}

# Without the error's own text, which can hold the answer or a path.
function Invoke-App([hashtable]$Request) {
    try { return Invoke-RestMethod @Request -WebSession $session } catch { throw "FAIL: the app refused a request" }
}

# Has the app ask for a file or a folder, answers the dialog with this message, and returns what the app says of it.
function Invoke-FileDialog([IntPtr]$Window, [string]$Kind, [uint32]$Message, [int]$Parameter) {
    $choice = Invoke-App @{
        Uri = "$base/api/file-choices"; Method = "Post"; Body = "{`"kind`":`"$Kind`"}"; ContentType = "application/json"
    }
    Wait-Until "no $Kind dialog belongs to the window" 30 { [Desk]::DialogsOf($Window).Count -eq 1 }
    Wait-Until "the window takes input behind the $Kind dialog" 5 { -not [Desk]::IsWindowEnabled($Window) }
    $dialog = [Desk]::DialogsOf($Window)[0]
    # In front of the app's window, whatever else is open.
    if ([Desk]::GetForegroundWindow() -ne $dialog) { Write-Output "NOTE: the $Kind dialog has not the focus" | Out-Host }
    # Until its list of files is there, it does not take an answer.
    Start-Sleep -Seconds 3
    [void][Desk]::PostMessage($dialog, $Message, [IntPtr]$Parameter, [IntPtr]::Zero)
    Wait-Until "the $Kind dialog did not close" 30 { [Desk]::DialogsOf($Window).Count -eq 0 }
    $script:answer = $null
    Wait-Until "the app has no answer from the $Kind dialog" 10 {
        $script:answer = Invoke-App @{ Uri = "$base/api/file-choices/$($choice.id)" }
        $script:answer.state -ne "ASKING"
    }
    Wait-Until "the $Kind dialog left the window without input" 5 { [Desk]::IsWindowEnabled($Window) }
    return $script:answer
}

# Has the app ask for a file and close its dialog itself, once that is open or while it is only on its way.
function Test-DialogCancel([IntPtr]$Window, [bool]$Open) {
    $choice = Invoke-App @{
        Uri = "$base/api/file-choices"; Method = "Post"; Body = "{`"kind`":`"BOOK`"}"; ContentType = "application/json"
    }
    if ($Open) { Wait-Until "no dialog to cancel opened" 30 { [Desk]::DialogsOf($Window).Count -eq 1 } }
    [void](Invoke-App @{ Uri = "$base/api/file-choices/$($choice.id)/cancel"; Method = "Post" })
    Wait-Until "a cancelled dialog has no answer (open: $Open)" 20 {
        (Invoke-App @{ Uri = "$base/api/file-choices/$($choice.id)" }).state -eq "CANCELLED"
    }
    Wait-Until "a cancelled dialog is still open (open: $Open)" 5 { [Desk]::DialogsOf($Window).Count -eq 0 }
    Wait-Until "a cancelled dialog left the window without input" 5 { [Desk]::IsWindowEnabled($Window) }
}

$shell = New-Object -ComObject Shell.Application
$links = @(
    (Join-Path $env:APPDATA "Microsoft\Windows\Start Menu\Programs\Money Redux"), [Environment]::GetFolderPath("Desktop")
) | ForEach-Object { Join-Path $_ "Money Redux.lnk" }
foreach ($link in $links) {
    if (-not (Test-Path $link)) { throw "FAIL: a shortcut is missing" }
    $item = $shell.Namespace((Split-Path $link)).ParseName((Split-Path $link -Leaf))
    if ($item.ExtendedProperty("System.AppUserModel.ID") -ne $appId) { throw "FAIL: a shortcut has no taskbar identity" }
}

$app = Start-Process $Exe -PassThru
try {
    Wait-Until "no window opened" 90 { [Desk]::AppWindows().Count -eq 1 }
    $window = [Desk]::AppWindows()[0]
    Wait-Until "the window has a taskbar identity of its own" 10 { [Desk]::AppUserModel($window, 5) -eq $appId }
    if ([Desk]::AppUserModel($window, 2) -ne "`"$Exe`"") { throw "FAIL: a pin of the window would not start the app" }
    # The browser sets its own identity again when a new profile's icon is ready.
    Start-Sleep -Seconds 10
    if ([Desk]::AppUserModel($window, 5) -ne $appId) { throw "FAIL: the window lost its taskbar identity" }

    Connect-App
    $answer = Invoke-FileDialog $window "BOOK" 0x10 0 # WM_CLOSE
    if ($answer.state -ne "CANCELLED") { throw "FAIL: a dialog that was closed ended in $($answer.state)" }
    $answer = Invoke-FileDialog $window "FOLDER" 0x111 1 # WM_COMMAND, IDOK: the folder it shows
    if ($answer.state -ne "CHOSEN") { throw "FAIL: a folder that was chosen ended in $($answer.state)" }
    if (-not (Test-Path -PathType Container $answer.folder)) { throw "FAIL: the folder chosen is no folder" }
    Test-DialogCancel $window $true
    Test-DialogCancel $window $false

    [void][Desk]::ShowWindow($window, 6) # minimise
    Wait-Until "the window was not minimised" 10 { [Desk]::IsIconic($window) }
    Invoke-SecondLaunch
    if ([Desk]::IsIconic($window)) { throw "FAIL: a second launch left the window minimised" }
    if ([Desk]::GetForegroundWindow() -ne $window) { throw "FAIL: a second launch did not bring the window forward" }
    if ([Desk]::AppWindows().Count -ne 1) { throw "FAIL: a second launch opened another window" }

    Invoke-SecondLaunch "--new-window=true"
    Wait-Until "--new-window opened no window" 60 { [Desk]::AppWindows().Count -eq 2 }
    Wait-Until "the second window has a taskbar identity of its own" 10 {
        @([Desk]::AppWindows() | Where-Object { [Desk]::AppUserModel($_, 5) -ne $appId }).Count -eq 0
    }

    foreach ($w in [Desk]::AppWindows()) { [void][Desk]::PostMessage($w, 0x10, [IntPtr]::Zero, [IntPtr]::Zero) } # close
    Wait-Until "the windows did not close" 20 { [Desk]::AppWindows().Count -eq 0 }
    # Within the shutdown grace: the same server opens a window again.
    Invoke-SecondLaunch
    Wait-Until "a launch in the shutdown grace opened no window" 60 { [Desk]::AppWindows().Count -eq 1 }
    if ($app.HasExited) { throw "FAIL: the server did not wait out its grace" }

    foreach ($w in [Desk]::AppWindows()) { [void][Desk]::PostMessage($w, 0x10, [IntPtr]::Zero, [IntPtr]::Zero) }
    if (-not $app.WaitForExit(60000)) { throw "FAIL: the app did not stop once its window closed" }
    if ($app.ExitCode -ne 0) { throw "FAIL: the app stopped with $($app.ExitCode)" }
} finally {
    if (-not $app.HasExited) { taskkill /PID $app.Id /T /F | Out-Null }
}
Write-Output "PASS: one taskbar identity, the file dialog belongs to the window, and a second launch brings the window forward"
