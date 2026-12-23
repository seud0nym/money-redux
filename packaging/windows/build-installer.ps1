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
Get-ChildItem $out -Filter *.msi | ForEach-Object { Write-Output "Built $($_.Name)" }
