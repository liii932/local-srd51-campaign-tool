# Sourced by the Windows DM launcher, while it owns the instance lock.
. (Join-Path $PSScriptRoot 'dm-managed-tomcat.ps1')

function Get-DmLocalDeploymentPath([string]$Path) {
    if ($Path -notmatch '^[A-Za-z]:[\\/]' -or $Path.Substring(2) -match '[:*?"<>|\x00-\x1f\x7f-\x9f]|(?:^|[\\/])[^\\/]*[. ](?:[\\/]|$)') {
        throw "A normalized local Windows path is required for WAR deployment: $Path"
    }
    $full = [IO.Path]::TrimEndingDirectorySeparator([IO.Path]::GetFullPath($Path))
    if ([IO.Path]::GetPathRoot($full) -eq $full) { throw "Use a dedicated WAR deployment path: $Path" }
    $drive = [IO.DriveInfo]::new([IO.Path]::GetPathRoot($full))
    if ($drive.DriveType -ne [IO.DriveType]::Fixed -or $drive.DriveFormat -ne 'NTFS') {
        throw "WAR deployment requires a local fixed NTFS volume: $full"
    }
    $components = [Collections.Generic.List[string]]::new()
    for ($current = $full; $current; $current = [IO.Path]::GetDirectoryName($current)) {
        $components.Insert(0, $current)
    }
    foreach ($current in $components) {
        $item = Get-DmDeploymentItem $current
        if ($null -eq $item) { continue }
        $parent = [IO.Path]::GetDirectoryName($current)
        # Get-Item can resolve an NTFS short name. Require the actual directory entry
        # so aliases cannot bypass the overlap check.
        if ($parent -and -not [Linq.Enumerable]::Contains[string](
                [IO.Directory]::EnumerateFileSystemEntries($parent), $current, [StringComparer]::OrdinalIgnoreCase)) {
            throw "Use the long filesystem path for WAR deployment: $current"
        }
    }
    return $full
}

function Get-DmDeploymentItem([string]$Path) {
    try {
        $item = Get-Item -LiteralPath $Path -Force -ErrorAction Stop
    } catch [System.Management.Automation.ItemNotFoundException] {
        return $null
    }
    if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) {
        throw "WAR deployment cannot follow a link or reparse point: $Path"
    }
    return $item
}

function Get-DmFileHash([string]$Path) {
    if ((Get-DmDeploymentItem $Path)?.PSIsContainer -ne $false) { throw "Missing deployment file: $Path" }
    return (Get-FileHash -LiteralPath $Path -Algorithm SHA256 -ErrorAction Stop).Hash
}

function Assert-DmExternalDirectory([string]$Path, [string]$Label) {
    for ($ancestor = $Path; $ancestor; $ancestor = [IO.Path]::GetDirectoryName($ancestor)) {
        $directory = Get-DmDeploymentItem $ancestor
        if ($null -ne $directory -and -not $directory.PSIsContainer) {
            throw "$Label must be a directory: $ancestor"
        }
        if ($null -ne (Get-DmDeploymentItem (Join-Path $ancestor '.git'))) {
            throw "$Label must be outside Git checkouts: $Path"
        }
    }
}

function Test-DmRunEntries([string]$StorageRoot) {
    # With Tomcat stopped there is no HTTP readiness result. A partially
    # allocated run needs the same protection as a complete working database.
    $storage = Get-DmDeploymentItem (Get-DmLocalDeploymentPath $StorageRoot)
    if ($null -eq $storage) { return $false }
    if (-not $storage.PSIsContainer) { throw "Storage root must be a directory: $StorageRoot" }
    $runs = Get-DmDeploymentItem (Join-Path $storage.FullName 'runs')
    if ($null -eq $runs) { return $false }
    if (-not $runs.PSIsContainer) { throw "Invalid runs directory in $StorageRoot" }
    return $null -ne (Get-ChildItem -LiteralPath $runs.FullName -Force -ErrorAction Stop | Select-Object -First 1)
}

function Test-DmStorageReset([string]$StorageRoot, [string]$ResetStorageOnUpdate,
        [string]$BackupRoot, [string]$CandidateHash, [string]$ActiveHash) {
    if (-not $ResetStorageOnUpdate) { return $false }
    $root = Get-DmLocalDeploymentPath $StorageRoot
    if ($root -ne (Get-DmLocalDeploymentPath $ResetStorageOnUpdate)) {
        throw '快捷方式授权清空的目录与 ROOT.xml 中的战役根不一致，已停止。'
    }
    $backup = Get-DmLocalDeploymentPath $BackupRoot
    Assert-DmDisjointDeploymentPaths @($root, $backup)
    if ([IO.Path]::GetPathRoot($root) -ne [IO.Path]::GetPathRoot($backup)) {
        throw '战役根和备份目录须在同一 NTFS 卷，才能整体移交原目录。'
    }
    return $CandidateHash -ne $ActiveHash
}

function Assert-DmStorageUpdate([string]$StorageRoot, [bool]$ResetStorage) {
    if (-not $ResetStorage) {
        if (Test-DmRunEntries $StorageRoot) {
            throw '存储根的 runs 目录非空，已阻止更换 WAR。请用已安装版核对并恢复战役，保存并结束后再更新。'
        }
        return
    }
    $root = Get-DmDeploymentItem (Get-DmLocalDeploymentPath $StorageRoot)
    if ($null -eq $root) { return }
    if (-not $root.PSIsContainer) { throw "Storage root must be a directory: $StorageRoot" }
    foreach ($item in Get-ChildItem -LiteralPath $root.FullName -Force -ErrorAction Stop) {
        if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint -or
                ($item.PSIsContainer -and $item.Name -cnotin @('runs', 'saves', 'save-metadata', 'rule-library')) -or
                (-not $item.PSIsContainer -and $item.Name -cne 'instance.lock')) {
            throw "战役根包含无法确认的内容，已停止换包：$($item.FullName)"
        }
    }
}

function Assert-DmDisjointDeploymentPaths([string[]]$Paths) {
    for ($first = 0; $first -lt $Paths.Count; $first++) {
        for ($second = $first + 1; $second -lt $Paths.Count; $second++) {
            $a = $Paths[$first] + '\'
            $b = $Paths[$second] + '\'
            if ($a.StartsWith($b, [StringComparison]::OrdinalIgnoreCase) -or
                    $b.StartsWith($a, [StringComparison]::OrdinalIgnoreCase)) {
                throw "Overlapping WAR deployment paths: $($Paths[$first]) and $($Paths[$second])"
            }
        }
    }
}

function New-DmPrivateDeploymentDirectory([string]$Path) {
    if ($null -ne (Get-DmDeploymentItem $Path)) { throw "Deployment directory already exists: $Path" }
    $owner = [Security.Principal.WindowsIdentity]::GetCurrent().User
    $inheritance = [Security.AccessControl.InheritanceFlags]'ContainerInherit,ObjectInherit'
    $acl = [Security.AccessControl.DirectorySecurity]::new()
    $acl.SetOwner($owner)
    $acl.SetAccessRuleProtection($true, $false)
    $acl.AddAccessRule([Security.AccessControl.FileSystemAccessRule]::new($owner,
            [Security.AccessControl.FileSystemRights]::FullControl, $inheritance,
            [Security.AccessControl.PropagationFlags]::None, [Security.AccessControl.AccessControlType]::Allow))
    [IO.FileSystemAclExtensions]::Create([IO.DirectoryInfo]::new($Path), $acl)
    $actual = Get-Acl -LiteralPath $Path -ErrorAction Stop
    $rules = @($actual.GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier]))
    if (-not $actual.AreAccessRulesProtected -or $actual.GetOwner([Security.Principal.SecurityIdentifier]) -ne $owner -or
            $rules.Count -ne 1 -or $rules[0].IdentityReference -ne $owner -or
            $rules[0].AccessControlType -ne [Security.AccessControl.AccessControlType]::Allow -or
            $rules[0].FileSystemRights -ne [Security.AccessControl.FileSystemRights]::FullControl -or
            $rules[0].InheritanceFlags -ne $inheritance -or
            $rules[0].PropagationFlags -ne [Security.AccessControl.PropagationFlags]::None) {
        throw "Private deployment ACL verification failed: $Path"
    }
}

function Copy-DmVerifiedDeploymentItem($Item, [string]$Destination) {
    if ($Item.Attributes -band [IO.FileAttributes]::ReparsePoint) {
        throw "WAR deployment cannot follow a link or reparse point: $($Item.FullName)"
    }
    if ($Item.PSIsContainer) {
        [IO.Directory]::CreateDirectory($Destination) | Out-Null
        foreach ($child in Get-ChildItem -LiteralPath $Item.FullName -Force -ErrorAction Stop) {
            Copy-DmVerifiedDeploymentItem $child ([IO.Path]::Combine($Destination, $child.Name)) | Out-Null
        }
        [IO.Directory]::SetLastWriteTimeUtc($Destination, $Item.LastWriteTimeUtc)
        return
    }
    # Create a new file inheriting the backup ACL. Copying source ACLs could
    # expose configuration or TLS material even inside the private directory.
    $source = [IO.File]::Open($Item.FullName, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::Read)
    try {
        $target = [IO.File]::Open($Destination, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
        try {
            $source.CopyTo($target)
            $target.Flush($true)
        } finally {
            $target.Dispose()
        }
        $source.Position = 0
        $expected = (Get-FileHash -InputStream $source -Algorithm SHA256 -ErrorAction Stop).Hash
        $actual = (Get-FileHash -LiteralPath $Destination -Algorithm SHA256 -ErrorAction Stop).Hash
        if ($actual -ne $expected) { throw "WAR deployment copy verification failed: $Destination" }
        [IO.File]::SetLastWriteTimeUtc($Destination, $Item.LastWriteTimeUtc)
        return $actual
    } finally {
        $source.Dispose()
    }
}

function Write-DmDeploymentRecord([string]$Path, $Record) {
    $json = ConvertTo-Json -InputObject $Record -Depth 6 -ErrorAction Stop
    $bytes = [Text.Encoding]::UTF8.GetBytes($json)
    $file = [IO.File]::Open($Path, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
    try {
        $file.Write($bytes, 0, $bytes.Length)
        $file.Flush($true)
    } finally {
        $file.Dispose()
    }
}

function Get-DmCandidateWar {
    param([Parameter(Mandatory)][string]$ProjectRoot)

    $pomPath = Join-Path $ProjectRoot 'pom.xml'
    $settings = [Xml.XmlReaderSettings]::new()
    $settings.DtdProcessing = [Xml.DtdProcessing]::Prohibit
    $settings.XmlResolver = $null
    $reader = [Xml.XmlReader]::Create($pomPath, $settings)
    try {
        $pom = [Xml.XmlDocument]::new()
        $pom.XmlResolver = $null
        $pom.Load($reader)
    } finally {
        $reader.Dispose()
    }
    $ns = [Xml.XmlNamespaceManager]::new($pom.NameTable)
    $ns.AddNamespace('m', 'http://maven.apache.org/POM/4.0.0')
    $project = $pom.SelectSingleNode('/m:project', $ns)
    if ($null -eq $project) { throw "Maven project missing from $pomPath" }
    $artifact = $project.SelectSingleNode('m:artifactId', $ns)?.InnerText.Trim()
    $version = $project.SelectSingleNode('m:version', $ns)?.InnerText.Trim()
    if ($artifact -notmatch '^[A-Za-z0-9][A-Za-z0-9_.-]*$' -or
            $version -notmatch '^[A-Za-z0-9][A-Za-z0-9_.-]*$' -or
            $project.SelectSingleNode('m:packaging', $ns)?.InnerText.Trim() -cne 'war') {
        throw "The Maven POM must specify a literal WAR artifact and version: $pomPath"
    }
    $name = $project.SelectSingleNode('m:build/m:finalName', $ns)?.InnerText.Trim()
    if ($null -eq $name) { $name = '${project.artifactId}-${project.version}' }
    $name = $name.Replace('${project.artifactId}', $artifact).Replace('${project.version}', $version)
    if ($name -notmatch '^[A-Za-z0-9][A-Za-z0-9_.-]*$' -or
            $null -ne $project.SelectSingleNode('m:build/m:directory', $ns)) {
        throw "The Maven WAR output path is unsupported: $pomPath"
    }
    $candidate = Join-Path $ProjectRoot "target/$name.war"
    $item = Get-DmDeploymentItem $candidate
    if ($null -eq $item -or $item.PSIsContainer) { throw "Build the current Maven WAR first: $candidate" }
    return $item.FullName
}

function Test-DmCandidateWar {
    param(
        [Parameter(Mandatory)][string]$ProjectRoot,
        [Parameter(Mandatory)][string]$CandidateWar,
        [Parameter(Mandatory)][string]$Python,
        [Parameter(Mandatory)][string]$JavaHome
    )

    $candidate = Get-DmLocalDeploymentPath $CandidateWar
    $jdkBin = Join-Path $JavaHome 'bin'
    $auditScript = Join-Path $ProjectRoot 'tools/storage/audit-war.py'
    $previousPath = $env:PATH
    $PSNativeCommandUseErrorActionPreference = $false
    $war = [IO.File]::Open($candidate, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::Read)
    try {
        $env:PATH = $jdkBin + [IO.Path]::PathSeparator + $previousPath
        Push-Location -LiteralPath $jdkBin -ErrorAction Stop
        try {
            $output = & $Python -I $auditScript $candidate
            if ($LASTEXITCODE -ne 0) { throw "WAR audit failed for $candidate (exit $LASTEXITCODE)" }
        } finally {
            Pop-Location
        }
        $audit = ConvertFrom-Json -InputObject ($output -join "`n") -ErrorAction Stop
        $hash = (Get-FileHash -InputStream $war -Algorithm SHA256 -ErrorAction Stop).Hash
        if ($audit.result -cne 'passed' -or $audit.sha256 -ne $hash -or $audit.bytes -ne $war.Length) {
            throw "WAR audit evidence does not match the candidate: $candidate"
        }
        Write-Host ($audit | ConvertTo-Json -Compress)
        return $hash
    } finally {
        $env:PATH = $previousPath
        $war.Dispose()
    }
}

function Restore-DmPreviousDeployment($Record, $Management) {
    if ($Record.management) {
        Assert-DmChangeOwner $Management $Record -BeforeRollback
    } elseif ($Management -or (Find-DmOperations $Record.storageRoot ([IO.Path]::GetDirectoryName($Record.backup)))) {
        throw 'Missing management snapshot for rollback.'
    }
    # A started candidate can already have expanded a new ROOT. Do not restore
    # only the WAR (or storage) while leaving that application in place.
    $retiredRoot = Join-Path $Record.transition 'previous-ROOT'
    $expanded = Get-DmDeploymentItem $Record.expandedRoot
    $retired = Get-DmDeploymentItem $retiredRoot
    $restoreRoot = $Record.hadExpandedRoot -and $null -eq $expanded -and ${retired}?.PSIsContainer
    if (-not $restoreRoot -and (($Record.hadExpandedRoot -and -not ${expanded}?.PSIsContainer) -or
            (-not $Record.hadExpandedRoot -and $null -ne $expanded) -or $null -ne $retired)) {
        throw "The expanded ROOT changed unexpectedly: $($Record.expandedRoot)"
    }
    $active = Get-DmDeploymentItem $Record.activeWar
    $currentHash = if ($null -ne $active) { Get-DmFileHash $Record.activeWar }
    if ($currentHash -and $currentHash -notin @($Record.previousWarSha256, $Record.candidateSha256)) {
        throw "The active WAR changed unexpectedly: $($Record.activeWar)"
    }
    if ($Record.resetStorage) {
        $original = Get-DmDeploymentItem $Record.previousStorage
        $storage = Get-DmDeploymentItem $Record.storageRoot
        if ($null -ne $original -or -not $Record.hadStorage) {
            if ($null -ne $storage) {
                # Only undo an empty replacement. Never remove newly written files.
                if (-not $storage.PSIsContainer -or (Get-ChildItem -LiteralPath $storage.FullName -Force -ErrorAction Stop)) {
                    throw "The replacement storage root is no longer empty: $($Record.storageRoot)"
                }
                [IO.Directory]::Move($Record.storageRoot, $Record.emptyStorage)
            }
            if ($Record.hadStorage) { [IO.Directory]::Move($Record.previousStorage, $Record.storageRoot) }
        } elseif (-not ${storage}?.PSIsContainer) {
            throw "The original storage root is unavailable: $($Record.storageRoot)"
        }
    }
    $failedWar = Join-Path $Record.transition 'failed-candidate.war'
    if ($currentHash -ne $Record.previousWarSha256) {
        if ($Record.previousWarSha256) {
            $backupWar = Get-DmDeploymentItem (Join-Path $Record.backup 'active/ROOT.war')
            $restoreWar = Join-Path $Record.transition 'restore.war'
            if ($null -eq $backupWar -or $backupWar.PSIsContainer -or
                    (Copy-DmVerifiedDeploymentItem $backupWar $restoreWar) -ne $Record.previousWarSha256) {
                throw "Previous WAR recovery evidence is unavailable: $($Record.backup)"
            }
            if ($currentHash) {
                [IO.File]::Replace($restoreWar, $Record.activeWar, $failedWar)
            } else {
                [IO.File]::Move($restoreWar, $Record.activeWar)
            }
            if ((Get-FileHash -LiteralPath $Record.activeWar -Algorithm SHA256 -ErrorAction Stop).Hash -ne
                    $Record.previousWarSha256) { throw "Restored WAR hash mismatch: $($Record.activeWar)" }
        } else {
            [IO.File]::Move($Record.activeWar, $failedWar)
        }
    }

    if ($restoreRoot) { [IO.Directory]::Move($retiredRoot, $Record.expandedRoot) }
    if ($Record.management) { Set-DmDeploymentChange $Management $Record -Rollback }
}

# Read-only preflight. The launcher can check these paths before it stops Tomcat.
function Resolve-DmDeploymentPaths {
    param(
        [Parameter(Mandatory)][string]$CandidateWar,
        [Parameter(Mandatory)][string]$CatalinaBase,
        [Parameter(Mandatory)][string]$StorageRoot,
        [Parameter(Mandatory)][string]$BackupRoot,
        [string[]]$AdditionalBackupPaths = @()
    )

    $base = Get-DmLocalDeploymentPath $CatalinaBase
    $storage = Get-DmLocalDeploymentPath $StorageRoot
    $backups = Get-DmLocalDeploymentPath $BackupRoot
    $candidate = Get-DmLocalDeploymentPath $CandidateWar
    $additional = @(foreach ($path in $AdditionalBackupPaths) { Get-DmLocalDeploymentPath $path })
    Assert-DmDisjointDeploymentPaths (@($base, $storage, $backups, $candidate) + $additional)
    Assert-DmExternalDirectory $backups 'Backup root'
    return @{
        CandidateWar = $candidate; CatalinaBase = $base; StorageRoot = $storage
        BackupRoot = $backups; AdditionalBackupPaths = $additional
    }
}

function Install-DmWar {
    param(
        [Parameter(Mandatory)][string]$CandidateWar,
        [Parameter(Mandatory)][ValidatePattern('^[0-9A-Fa-f]{64}$')][string]$ExpectedHash,
        [Parameter(Mandatory)][string]$CatalinaBase,
        [Parameter(Mandatory)][string]$StorageRoot,
        [Parameter(Mandatory)][string]$BackupRoot,
        [Parameter(Mandatory)][scriptblock]$AssertStopped,
        [string]$ResetStorageOnUpdate,
        [string[]]$AdditionalBackupPaths = @(),
        $Management
    )

    # Recheck after shutdown even when the caller already performed preflight.
    $paths = Resolve-DmDeploymentPaths -CandidateWar $CandidateWar -CatalinaBase $CatalinaBase `
        -StorageRoot $StorageRoot -BackupRoot $BackupRoot -AdditionalBackupPaths $AdditionalBackupPaths
    $base = $paths.CatalinaBase
    $storage = $paths.StorageRoot
    $backups = $paths.BackupRoot
    $candidate = $paths.CandidateWar
    $additional = $paths.AdditionalBackupPaths
    $webapps = Join-Path $base 'webapps'
    $marker = Join-Path $base '.dm-war-deployment-pending.json'
    if ($null -ne (Get-DmDeploymentItem $marker)) { throw "Unresolved WAR deployment: $marker" }
    if (-not (Get-DmDeploymentItem $webapps)?.PSIsContainer) {
        throw "Tomcat webapps directory is missing: $webapps"
    }
    $null = Get-DmDeploymentItem (Join-Path $base 'bin')
    $active = Join-Path $webapps 'ROOT.war'
    $expanded = Join-Path $webapps 'ROOT'
    $entries = @(
        @{ source = $active; relative = 'active/ROOT.war'; directory = $false }
        @{ source = $expanded; relative = 'active/ROOT'; directory = $true }
        @{ source = $storage; relative = 'storage'; directory = $true }
        @{ source = (Join-Path $base 'conf'); relative = 'conf'; directory = $true }
        @{ source = (Join-Path $base 'bin/setenv.bat'); relative = 'setenv.bat'; directory = $false }
        @{ source = (Join-Path $base 'bin/startup.bat'); relative = 'bin/startup.bat'; directory = $false }
        @{ source = (Join-Path $base 'bin/shutdown.bat'); relative = 'bin/shutdown.bat'; directory = $false }
        @{ source = (Join-Path $base 'bin/catalina.bat'); relative = 'bin/catalina.bat'; directory = $false }
    )
    for ($index = 0; $index -lt $additional.Count; $index++) {
        $entries += @{ source = $additional[$index]; relative = "additional/$($index + 1)"; directory = $null }
    }

    & $AssertStopped | Out-Null
    Assert-DmManagedInstall $Management $paths
    $installedHash = if (Test-Path -LiteralPath $active -PathType Leaf) {
        (Get-FileHash -LiteralPath (Get-DmLocalDeploymentPath $active) -Algorithm SHA256 -ErrorAction Stop).Hash
    }
    $resetStorage = Test-DmStorageReset $storage $ResetStorageOnUpdate $backups $ExpectedHash $installedHash
    if ($installedHash -eq $ExpectedHash) { return }
    Assert-DmStorageUpdate $storage $resetStorage
    $candidateItem = Get-DmDeploymentItem $candidate
    if ($null -eq $candidateItem -or $candidateItem.PSIsContainer) { throw "Candidate WAR is missing: $candidate" }
    foreach ($entry in $entries) {
        $entry['item'] = Get-DmDeploymentItem $entry.source
        $entry['hash'] = $null
        if ($null -ne $entry.item -and $null -ne $entry.directory -and $entry.item.PSIsContainer -ne $entry.directory) {
            throw "Unexpected backup source type: $($entry.source)"
        }
    }
    if (-not (Get-DmDeploymentItem $backups)?.PSIsContainer) {
        if ($null -ne (Get-DmDeploymentItem $backups)) { throw "Backup root must be a directory: $backups" }
        New-DmPrivateDeploymentDirectory $backups
    }
    $id = [DateTime]::UtcNow.ToString('yyyyMMddTHHmmssZ', [Globalization.CultureInfo]::InvariantCulture) +
        '-' + [guid]::NewGuid().ToString('N')
    $backup = Join-Path $backups $id
    $transition = Join-Path $base ".dm-war-deployment-$id"
    New-DmPrivateDeploymentDirectory $backup
    Write-Host "Deployment backup: $backup"
    $backupCandidatePath = Join-Path $backup 'candidate.war'
    if ((Copy-DmVerifiedDeploymentItem $candidateItem $backupCandidatePath) -ne $ExpectedHash) {
        throw "Candidate WAR changed after audit: $candidate"
    }
    foreach ($entry in $entries) {
        if ($null -eq $entry.item) { continue }
        $destination = Join-Path $backup $entry.relative
        [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($destination)) | Out-Null
        $entry.hash = Copy-DmVerifiedDeploymentItem $entry.item $destination
    }
    if ($entries[0].hash -ne $installedHash) { throw "Active WAR changed during backup: $active" }
    $record = [ordered]@{
        format = 2
        backup = $backup
        transition = $transition
        activeWar = $active
        expandedRoot = $expanded
        candidateWar = $backupCandidatePath
        candidateSha256 = $ExpectedHash
        previousWarSha256 = $entries[0].hash
        hadExpandedRoot = $null -ne $entries[1].item
        resetStorage = $resetStorage
        storageRoot = $storage
        hadStorage = $null -ne $entries[2].item
        previousStorage = Join-Path $backup 'previous-storage'
        emptyStorage = Join-Path $backup 'empty-storage'
        management = $null
        originals = @(foreach ($entry in $entries) {
            [ordered]@{ source = $entry.source; backup = (Join-Path $backup $entry.relative); present = $null -ne $entry.item }
        })
    }
    if ($Management) { $record.management = Save-DmDeploymentChange $Management $record }
    if ($resetStorage) { New-DmPrivateDeploymentDirectory $record.emptyStorage }
    Write-DmDeploymentRecord (Join-Path $backup 'deployment.json') $record
    New-DmPrivateDeploymentDirectory $transition
    Write-Host "Deployment staging and retired application paths: $transition"
    $staged = Join-Path $transition 'staged.war'
    if ((Copy-DmVerifiedDeploymentItem (Get-DmDeploymentItem $backupCandidatePath) $staged) -ne $ExpectedHash) {
        throw "Staged WAR hash mismatch: $staged"
    }
    & $AssertStopped | Out-Null
    Assert-DmManagedInstall $Management $paths
    Assert-DmStorageUpdate $storage $resetStorage
    if ($resetStorage -and ($null -ne (Get-DmDeploymentItem $storage)) -ne $record.hadStorage) {
        throw "Storage root changed during backup: $storage"
    }
    $currentActive = Get-DmDeploymentItem $active
    if (($null -ne $currentActive) -ne [bool]$record.previousWarSha256 -or
            ($null -ne $currentActive -and ($currentActive.PSIsContainer -or
                (Get-FileHash -LiteralPath $active -Algorithm SHA256 -ErrorAction Stop).Hash -ne $record.previousWarSha256)) -or
            (($null -ne (Get-DmDeploymentItem $expanded)) -ne $record.hadExpandedRoot)) {
        throw "The active deployment changed during backup: $webapps"
    }

    Write-DmDeploymentRecord $marker $record
    try {
        if ($record.hadExpandedRoot) {
            [IO.Directory]::Move($expanded, (Join-Path $transition 'previous-ROOT'))
        }
        if ($record.previousWarSha256) {
            [IO.File]::Replace($staged, $active, (Join-Path $transition 'previous.war'))
        } else {
            [IO.File]::Move($staged, $active)
        }
        if ((Get-FileHash -LiteralPath $active -Algorithm SHA256 -ErrorAction Stop).Hash -ne $ExpectedHash) {
            throw "Installed WAR hash mismatch: $active"
        }
        if ($resetStorage) {
            # The verified storage copy stays independent of the directory used for rollback.
            if ($record.hadStorage) { [IO.Directory]::Move($storage, $record.previousStorage) }
            [IO.Directory]::Move($record.emptyStorage, $storage)
        }
        # The external operator checks the active and pinned WARs, not our marker.
        # Publish its new hash only after every installation step has succeeded.
        if ($Management) { Set-DmDeploymentChange $Management $record }
        [IO.File]::Delete($marker)
    } catch {
        $installFailure = $_
        try {
            & $AssertStopped | Out-Null
            Restore-DmPreviousDeployment $record $Management
            [IO.File]::Delete($marker)
        } catch {
            throw "WAR installation failed ($installFailure). Automatic recovery stopped ($_). Keep Tomcat stopped and inspect $marker and $backup."
        }
        throw "WAR installation failed ($installFailure). The previous deployment is in place. Recovery evidence: $backup and $transition."
    }
    Write-Host "Installed WAR: $active ($ExpectedHash)"
    if ($resetStorage) { Write-Host "已启用空白战役根 $storage，原数据保留在 $backup" }
}
