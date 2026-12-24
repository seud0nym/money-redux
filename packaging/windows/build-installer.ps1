# Builds the Windows installer from the jar that `mvn -B verify` makes. Needs JDK 25 (jpackage) and the WiX Toolset.
#   powershell -ExecutionPolicy Bypass -File packaging\windows\build-installer.ps1 [-Version 1.2.3] [-Jar <jar>]
# The installer is written to server\target\installer.
param(
    # MSI versions are numbers only. Default: the project's version, without any -SNAPSHOT.
    [string]$Version,
    [string]$Jar = "server/target/money-redux.jar"
)
$ErrorActionPreference = "Stop"

# The paths in jpackage.args are relative to the repository root.
Set-Location (Join-Path $PSScriptRoot "..\..")

if (-not $Version) {
    $Version = ([xml](Get-Content -Raw pom.xml)).project.version
}
$Version = $Version -replace '^v', '' -replace '-.*$', ''

if (-not (Test-Path $Jar)) {
    throw "No jar. Build it first: mvn -B verify"
}
$stage = "server/target/installer-input"
$out = "server/target/installer"
foreach ($folder in $stage, $out) {
    if (Test-Path $folder) { Remove-Item -Recurse -Force $folder }
}
# jpackage packs everything in the input folder, so it holds the jar alone.
New-Item -ItemType Directory -Force $stage | Out-Null
Copy-Item $Jar (Join-Path $stage "money-redux.jar")

# --verbose shows why WiX refused, which is otherwise hidden.
# Quoted: a bare @ is PowerShell's splatting operator.
& jpackage "@packaging/windows/jpackage.args" --input $stage --dest $out --app-version $Version --verbose
if ($LASTEXITCODE -ne 0) {
    throw "jpackage failed with exit code $LASTEXITCODE"
}
$msi = @(Get-ChildItem $out -Filter *.msi)
if ($msi.Count -ne 1) { throw "Expected one installer" }

# Give the shortcuts the app's taskbar identity, which jpackage has no option for. The running app gives its window the
# same one (AppWindow.APP_ID, checked by TaskbarIdentityTest), so the window shows under the pinned icon. Never change
# it: a shortcut that is already pinned keeps the old one.
$appId = "MoneyRedux.MoneyRedux"
$installer = New-Object -ComObject WindowsInstaller.Installer
$database = $installer.OpenDatabase($msi[0].FullName, 1) # 1: changes are kept at Commit
function Invoke-Sql([string]$Sql) {
    $view = $database.OpenView($Sql)
    $view.Execute()
    $view.Close()
}
$shortcuts = @()
$view = $database.OpenView("SELECT ``Shortcut`` FROM ``Shortcut``")
$view.Execute()
while ($row = $view.Fetch()) { $shortcuts += $row.StringData(1) }
$view.Close()
if ($shortcuts.Count -eq 0) { throw "The installer has no shortcuts" }
Invoke-Sql ("CREATE TABLE ``MsiShortcutProperty`` (``MsiShortcutProperty`` CHAR(72) NOT NULL, " +
    "``Shortcut_`` CHAR(72) NOT NULL, ``PropertyKey`` CHAR(255) NOT NULL, ``PropVariantValue`` CHAR(255) NOT NULL " +
    "PRIMARY KEY ``MsiShortcutProperty``)")
$n = 0
foreach ($shortcut in $shortcuts) {
    $n++
    Invoke-Sql ("INSERT INTO ``MsiShortcutProperty`` (``MsiShortcutProperty``, ``Shortcut_``, ``PropertyKey``, " +
        "``PropVariantValue``) VALUES ('AppId$n', '$shortcut', 'System.AppUserModel.ID', '$appId')")
}
$database.Commit()
# Let go of the file, or the next step finds it in use.
$view = $null
foreach ($object in $database, $installer) { [void][Runtime.InteropServices.Marshal]::ReleaseComObject($object) }
[GC]::Collect()
[GC]::WaitForPendingFinalizers()

Write-Output "Built $($msi[0].Name)"
