#requires -Version 7.3
# Offline tests only. No Tomcat, network, installed application or campaign is used.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. (Join-Path $PSScriptRoot 'dm-war-deployment.ps1')

function Assert-DmRejection([scriptblock]$Action, [string]$Expected) {
    try { & $Action } catch {
        if ($_.Exception.Message -notlike "*$Expected*") { throw }
        return
    }
    throw "Expected rejection: $Expected"
}

$fixture = [IO.Directory]::CreateTempSubdirectory('dm-launch-test-').FullName
$root = Join-Path $fixture 'storage'
$runs = Join-Path $root 'runs'
$pending = Join-Path $runs '.prepare-test'
$base = Join-Path $fixture 'tomcat'
$bin = Join-Path $base 'bin'
$external = Join-Path $fixture 'tomcat-tls'
$scripts = @('setenv.bat', 'startup.bat', 'shutdown.bat', 'catalina.bat')
$backups = Join-Path $fixture 'backups'
$war = Join-Path $fixture 'candidate.war'
$installed = Join-Path $base 'webapps/ROOT.war'
$expanded = Join-Path $base 'webapps/ROOT'
$save = Join-Path $root 'saves/checkpoint'
$pointerPath = 'save-metadata/last.json'
$pointer = Join-Path $root $pointerPath
$pointerData = '{"fileKey":"checkpoint"}'
try {
    if (Test-DmRunEntries $root) { throw 'Missing runs directory blocked initial setup.' }
    [IO.Directory]::CreateDirectory($runs) | Out-Null
    if (Test-DmRunEntries $root) { throw 'Empty runs directory blocked an update.' }
    [IO.Directory]::CreateDirectory($pending) | Out-Null
    if (-not (Test-DmRunEntries $root)) { throw 'An unfinished allocation was ignored.' }
    [IO.Directory]::Delete($pending)
    [IO.File]::WriteAllText($pending, 'test')
    if (-not (Test-DmRunEntries $root)) { throw 'An unknown run entry was ignored.' }
    [IO.File]::Delete($pending)
    [IO.Directory]::Delete($runs)
    [IO.File]::WriteAllText($runs, 'test')
    Assert-DmRejection { Test-DmRunEntries $root } 'Invalid runs directory'
    [IO.File]::Delete($runs)
    foreach ($dir in @($pending, (Split-Path $save), (Split-Path $pointer), $expanded, $bin, $external,
            (Join-Path $root 'rule-library'))) {
        [IO.Directory]::CreateDirectory($dir) | Out-Null
    }
    foreach ($scriptName in $scripts) {
        [IO.File]::WriteAllText((Join-Path $bin $scriptName), "fixture-$scriptName")
    }
    [IO.File]::WriteAllText((Join-Path $bin 'unrelated.bat'), 'not a startup script')
    [IO.File]::WriteAllText((Join-Path $external 'sample.txt'), 'external fixture')
    [IO.File]::WriteAllText($war, 'new')
    [IO.File]::WriteAllText($installed, 'old')
    [IO.File]::WriteAllText($save, 'old progress')
    [IO.File]::WriteAllText($pointer, $pointerData)
    $inputs = @{
        CandidateWar = $war; CatalinaBase = $base; StorageRoot = $root; BackupRoot = $backups
    }
    # A sibling with the same name prefix is safe. Ancestors, descendants and duplicates are not.
    foreach ($conflict in @((Join-Path $bin 'startup.bat'), $runs, (Join-Path $backups 'extra'), $war,
            $fixture, (Join-Path $external 'sample.txt'), $external.ToUpperInvariant())) {
        Assert-DmRejection {
            Resolve-DmDeploymentPaths @inputs -AdditionalBackupPaths @($external, $conflict)
        } 'Overlapping WAR deployment paths'
    }
    $checkout = Join-Path $fixture 'checkout'
    [IO.Directory]::CreateDirectory((Join-Path $checkout '.git')) | Out-Null
    $inputs.BackupRoot = Join-Path $checkout 'backups'
    Assert-DmRejection { Resolve-DmDeploymentPaths @inputs } 'outside Git checkouts'
    $inputs.BackupRoot = $backups
    $params = Resolve-DmDeploymentPaths @inputs -AdditionalBackupPaths @($external)
    if (Test-Path -LiteralPath $backups) { throw 'Preflight created the backup root.' }
    $params.ExpectedHash = (Get-FileHash -LiteralPath $war).Hash
    $params.AssertStopped = { throw 'Invalid paths reached the stopped-instance callback.' }
    $invalid = $params.Clone()
    $invalid.AdditionalBackupPaths = @($external, (Join-Path $bin 'startup.bat'))
    Assert-DmRejection { Install-DmWar @invalid } 'Overlapping WAR deployment paths'
    # A path can change between the launcher's preflight and the installer's independent check.
    [IO.File]::WriteAllText($backups, 'unexpected file')
    Assert-DmRejection { Install-DmWar @params } 'Backup root must be a directory'
    [IO.File]::Delete($backups)
    $params.AssertStopped = {}
    Assert-DmRejection { Install-DmWar @params } 'runs'
    Assert-DmRejection { Install-DmWar @params -ResetStorageOnUpdate $base } 'ROOT.xml'
    Assert-DmRejection { Test-DmStorageReset $root $root $runs 'a' 'b' } 'Overlapping'
    $params.ResetStorageOnUpdate = $root
    $unknown = Join-Path $root 'unrelated.txt'
    [IO.File]::WriteAllText($unknown, 'other')
    Assert-DmRejection { Install-DmWar @params } 'unrelated.txt'
    [IO.File]::Delete($unknown)
    $unknownDirectory = Join-Path $root 'unknown-directory'
    [IO.Directory]::CreateDirectory($unknownDirectory) | Out-Null
    Assert-DmRejection { Install-DmWar @params } 'unknown-directory'
    [IO.Directory]::Delete($unknownDirectory)
    if (Test-Path -LiteralPath $backups) { throw 'Invalid requests reached backup.' }

    $params.ExpectedHash = '0' * 64
    Assert-DmRejection { Install-DmWar @params } 'Candidate WAR changed'
    if ([IO.File]::ReadAllText($installed) -cne 'old' -or -not (Test-DmRunEntries $root)) {
        throw 'Audit mismatch touched the installation.'
    }
    $params.ExpectedHash = (Get-FileHash -LiteralPath $war).Hash
    Install-DmWar @params
    $manifest = @(Get-ChildItem -LiteralPath $backups -Filter deployment.json -Recurse)
    if ($manifest.Count -ne 1) { throw 'Expected a single completed deployment.' }
    $record = Get-Content -LiteralPath $manifest[0].FullName -Raw | ConvertFrom-Json
    foreach ($scriptName in $scripts) {
        $source = Join-Path $bin $scriptName
        $entry = @($record.originals | Where-Object source -eq $source)
        $relative = if ($scriptName -eq 'setenv.bat') { $scriptName } else { "bin/$scriptName" }
        if ($entry.Count -ne 1 -or -not $entry[0].present -or
                $entry[0].backup -ne (Join-Path $record.backup $relative) -or
                [IO.File]::ReadAllText($entry[0].backup) -cne "fixture-$scriptName") {
            throw "Missing or incorrect startup backup: $scriptName"
        }
    }
    if ((Test-Path -LiteralPath (Join-Path $record.backup 'bin/unrelated.bat')) -or
            [IO.File]::ReadAllText((Join-Path $record.backup 'additional/1/sample.txt')) -cne 'external fixture') {
        throw 'Unexpected internal or external backup selection.'
    }
    if (-not $record.resetStorage -or [IO.File]::ReadAllText($installed) -cne 'new' -or
            (Test-Path -LiteralPath $expanded) -or (Get-ChildItem -LiteralPath $root -Force) -or
            -not (Get-Acl -LiteralPath $root).AreAccessRulesProtected -or
            [IO.File]::ReadAllText((Join-Path $record.backup 'storage/saves/checkpoint')) -cne 'old progress' -or
            [IO.File]::ReadAllText((Join-Path $record.backup "storage/$pointerPath")) -cne $pointerData -or
            [IO.File]::ReadAllText((Join-Path $record.previousStorage $pointerPath)) -cne $pointerData -or
            -not (Test-DmRunEntries $record.previousStorage)) { throw 'Replacement or verified backup failed.' }

    [IO.Directory]::CreateDirectory($runs) | Out-Null
    [IO.File]::WriteAllText($pending, 'new progress')
    Install-DmWar @params
    if ([IO.File]::ReadAllText($pending) -cne 'new progress') { throw 'Same WAR reset progress.' }
    Assert-DmRejection { Restore-DmPreviousDeployment $record } 'no longer empty'
    [IO.File]::Delete($pending)
    [IO.Directory]::Delete($runs)
    Restore-DmPreviousDeployment $record
    if ([IO.File]::ReadAllText($installed) -cne 'old' -or -not (Test-Path -LiteralPath $expanded) -or
            -not (Test-DmRunEntries $root) -or [IO.File]::ReadAllText($save) -cne 'old progress' -or
            [IO.File]::ReadAllText($pointer) -cne $pointerData) {
        throw 'Rollback did not restore the matching application and storage.'
    }
    # Fail the last directory rename, after both the WAR and the old root have moved.
    $failureRoot = Join-Path $fixture 'rollback-backups'
    $params.BackupRoot = $failureRoot
    $stops = @{ count = 0 }
    $params.AssertStopped = {
        $stops.count++
        if ($stops.count -eq 2) {
            $dirs = @(Get-ChildItem -LiteralPath $failureRoot -Directory)
            if ($dirs.Count -ne 1) { throw 'Unexpected test staging path.' }
            $empty = Get-DmLocalDeploymentPath (Join-Path $dirs[0].FullName 'empty-storage')
            if (-not $empty.StartsWith($failureRoot + '\', [StringComparison]::OrdinalIgnoreCase)) {
                throw "Unexpected test staging path $empty under $failureRoot."
            }
            [IO.Directory]::Delete($empty)
        }
    }
    Assert-DmRejection { Install-DmWar @params } 'The previous deployment is in place'
    if ([IO.File]::ReadAllText($installed) -cne 'old' -or -not (Test-Path -LiteralPath $expanded) -or
            -not (Test-DmRunEntries $root) -or [IO.File]::ReadAllText($save) -cne 'old progress' -or
            [IO.File]::ReadAllText($pointer) -cne $pointerData -or
            (Test-Path -LiteralPath (Join-Path $base '.dm-war-deployment-pending.json'))) {
        throw 'Automatic rollback left a partial deployment.'
    }
    $params.AssertStopped = {}
    $params.BackupRoot = $backups
    [IO.Directory]::Delete($pending)
    $params.Remove('ResetStorageOnUpdate')
    Install-DmWar @params
    if ([IO.File]::ReadAllText($save) -cne 'old progress' -or [IO.File]::ReadAllText($pointer) -cne $pointerData) {
        throw 'Default deployment reset storage.'
    }

    $params.CatalinaBase = Join-Path $fixture 'first-install'
    [IO.Directory]::CreateDirectory((Join-Path $params.CatalinaBase 'webapps')) | Out-Null
    $params.StorageRoot = Join-Path $fixture 'fresh-storage'
    $params.BackupRoot = Join-Path $fixture 'first-backups'
    $params.Remove('AdditionalBackupPaths')
    $params.ResetStorageOnUpdate = $params.StorageRoot
    Install-DmWar @params
    $initial = Get-ChildItem -LiteralPath $params.BackupRoot -Filter deployment.json -Recurse
    $initialRecord = Get-Content -LiteralPath $initial.FullName -Raw | ConvertFrom-Json
    foreach ($scriptName in $scripts) {
        $source = Join-Path $params.CatalinaBase "bin/$scriptName"
        $entry = @($initialRecord.originals | Where-Object source -eq $source)
        if ($entry.Count -ne 1 -or $entry[0].present -or (Test-Path -LiteralPath $entry[0].backup)) {
            throw "Missing startup file was not recorded as absent: $scriptName"
        }
    }
    if (-not (Test-Path -LiteralPath $params.StorageRoot -PathType Container) -or
            [IO.File]::ReadAllText((Join-Path $params.CatalinaBase 'webapps/ROOT.war')) -cne 'new') {
        throw 'Initial install failed.'
    }
} finally {
    $target = Get-DmLocalDeploymentPath $fixture
    if ([IO.Path]::GetDirectoryName($target) -eq [IO.Path]::TrimEndingDirectorySeparator([IO.Path]::GetTempPath()) -and
            [IO.Path]::GetFileName($target).StartsWith('dm-launch-test-')) {
        Remove-Item -LiteralPath $target -Force -Recurse
    }
}
Write-Host 'DM launcher offline checks passed.'
