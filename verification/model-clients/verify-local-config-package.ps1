param([string] $OutputDirectory = 'target/model-client-package-check')

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$windowsPackagingHost = $PSVersionTable.PSEdition -ne 'Core' -or $IsWindows
$pathComparison = if ($windowsPackagingHost) { [StringComparison]::OrdinalIgnoreCase } else { [StringComparison]::Ordinal }
$fixtureRoot = [IO.Path]::GetFullPath((Join-Path $repoRoot $OutputDirectory))
$allowedRoot = (Join-Path $repoRoot 'target') + [IO.Path]::DirectorySeparatorChar
if (-not $fixtureRoot.StartsWith($allowedRoot, $pathComparison)) {
    throw 'OutputDirectory must be a child of the repository target directory.'
}
if (Test-Path -LiteralPath $fixtureRoot) {
    throw 'OutputDirectory already exists; select a new directory to preserve prior evidence.'
}
$ancestor = Split-Path $fixtureRoot -Parent
$targetRoot = Join-Path $repoRoot 'target'
while ($ancestor.StartsWith($targetRoot, $pathComparison)) {
    if ((Test-Path -LiteralPath $ancestor) -and
        ((Get-Item -LiteralPath $ancestor -Force).Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw 'OutputDirectory ancestors must not redirect outside the repository target directory.'
    }
    if ($ancestor.Equals($targetRoot, $pathComparison)) { break }
    $ancestor = Split-Path $ancestor -Parent
}

$resources = Join-Path $fixtureRoot 'src/main/resources'
$source = Join-Path $fixtureRoot 'src/main/java/fixture'
New-Item -ItemType Directory -Path (Join-Path $resources 'config'), $source -Force | Out-Null
# Copy only the public POM. Never copy resources or personal application-local.yml files.
Copy-Item -LiteralPath (Join-Path $repoRoot 'pom.xml') -Destination (Join-Path $fixtureRoot 'pom.xml')
[IO.File]::WriteAllText((Join-Path $source 'Application.java'),
    'package fixture; public class Application { public static void main(String[] args) {} }')
foreach ($relative in @('application-local.yml', 'config/application-local.yml')) {
    [IO.File]::WriteAllText((Join-Path $resources $relative), 'fixture-only: synthetic-local-config')
}
[IO.File]::WriteAllText((Join-Path $resources 'application.yml'), 'fixture-only: public-config')

$buildDirectory = Join-Path $fixtureRoot 'target'
$mavenArguments = @('-s', (Join-Path $repoRoot '.mvn/settings-ci.xml'), '-f', (Join-Path $fixtureRoot 'pom.xml'),
    "-Dwebforge.build.directory=$buildDirectory", '-DskipTests', '-B', 'clean', 'package')
# This fixture has no tests. It exercises the actual project's packaging plugins and exclusions.
Push-Location $repoRoot
try {
    if (-not $windowsPackagingHost) {
        & sh (Join-Path $repoRoot 'mvnw') @mavenArguments
    } else {
        & (Join-Path $repoRoot 'mvnw.cmd') @mavenArguments
    }
    if ($LASTEXITCODE -ne 0) { throw 'Synthetic packaging build failed.' }
} finally {
    Pop-Location
}

foreach ($relative in @('application-local.yml', 'config/application-local.yml')) {
    if (-not (Test-Path -LiteralPath (Join-Path $buildDirectory "classes/$relative"))) {
        throw "Synthetic resource did not enter the packaging input: $relative"
    }
}
Add-Type -AssemblyName System.IO.Compression.FileSystem
$archives = @(Get-ChildItem -LiteralPath $buildDirectory -File | Where-Object {
    $_.Name -match '\.jar(?:\.original)?$'
})
if ($archives.Count -ne 2) { throw 'Expected the executable JAR and the original plain JAR.' }
$records = foreach ($archive in $archives) {
    $zip = [IO.Compression.ZipFile]::OpenRead($archive.FullName)
    try {
        $localEntries = @($zip.Entries | Where-Object { $_.FullName -match '(^|/)application-local\.yml$' } |
            ForEach-Object { $_.FullName })
        $publicEntries = @($zip.Entries | Where-Object { $_.FullName -match '(^|/)application\.yml$' })
        [pscustomobject]@{ archive = $archive.Name; localEntries = $localEntries; publicConfigPresent = $publicEntries.Count -eq 1 }
    } finally {
        $zip.Dispose()
    }
}
$records | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath (Join-Path $fixtureRoot 'package-check.json') -Encoding utf8
foreach ($record in $records) {
    Write-Output "$($record.archive): local entries=$($record.localEntries.Count), public config=$($record.publicConfigPresent)"
    foreach ($entry in $record.localEntries) { Write-Output "Forbidden local config entry: $entry" }
}
if (@($records | Where-Object { $_.localEntries.Count -gt 0 -or -not $_.publicConfigPresent }).Count -gt 0) {
    throw 'Local configuration packaging contract failed; see package-check.json (entry names only).'
}
Write-Output 'Packaging contract passed: both synthetic local configurations excluded from both JARs.'
