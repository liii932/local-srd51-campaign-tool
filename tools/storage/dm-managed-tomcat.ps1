# Shared disk protocol with the Windows DM-only operator. Never execute a controller
# discovered on disk. The desktop owns operation.lock for its entire operation.
function Find-DmOperations([string]$StorageRoot, [string]$BackupRoot) {
    $found = $null
    foreach ($root in @($StorageRoot, $BackupRoot)) {
        $parent = [IO.Path]::GetDirectoryName([IO.Path]::TrimEndingDirectorySeparator($root))
        if (-not $parent) { continue }
        $directory = Join-Path $parent 'operations'
        if ($directory -eq $found -or $null -eq (Get-DmDeploymentItem $directory)) { continue }
        foreach ($name in 'deployment.json', 'runtime.json', 'tomcat.ps1', 'operation.lock',
                'deployment.json.pending', 'runtime.json.pending') {
            if ($null -eq (Get-DmDeploymentItem (Join-Path $directory $name))) { continue }
            if ($found) { throw 'Multiple Tomcat management directories. Verify the storage and backup roots.' }
            $found = Get-DmLocalDeploymentPath $directory
            break
        }
    }
    return $found
}

function Assert-DmManagementLock($Manager) {
    if ($null -eq $Manager -or -not $Manager.Lock.CanRead -or
            $Manager.Lock.Name -ne (Join-Path $Manager.Directory 'operation.lock')) {
        throw 'An exclusive Tomcat management lock is required.'
    }
    foreach ($path in $Manager.Deployment, $Manager.Runtime) {
        if ($null -ne (Get-DmDeploymentItem "$path.pending")) {
            throw "Incomplete management write. Inspect $path.pending before continuing."
        }
    }
}

function Read-DmManagedDeployment($Manager, [string]$Path, [string]$ExpectedHash) {
    if ((Get-DmFileHash $Path) -ne $ExpectedHash) { throw "Tomcat deployment record changed: $Path" }
    $config = Get-Content -LiteralPath $Path -Raw -Encoding utf8 | ConvertFrom-Json
    if ($config.schema -ne 1 -or $config.mode -cne 'DM_ONLY' -or
            $config.ownerSid -ne $Manager.OwnerSid -or $config.catalinaBase -ne $Manager.Base -or
            $config.javaHome -ne $Manager.JavaHome -or $config.storageRoot -ne $Manager.Storage -or
            $config.warSha256 -notmatch '^[0-9a-f]{64}$') {
        throw "Tomcat deployment identity mismatch: $Path"
    }
    $backup = Get-DmLocalDeploymentPath $config.backup
    Assert-DmExternalDirectory $backup 'Managed WAR backup'
    $pin = Get-DmLocalDeploymentPath $config.candidateWar
    if (-not $pin.StartsWith($backup + '\', [StringComparison]::OrdinalIgnoreCase)) {
        throw 'The managed WAR must be a fixed copy in its deployment backup.'
    }
    Assert-DmDisjointDeploymentPaths @($backup, $Manager.Directory, $Manager.Base, $Manager.Storage)
    if ((Get-DmFileHash $pin) -ne $config.warSha256) {
        throw "Pinned WAR does not match the Tomcat deployment record: $pin"
    }
    return $config
}

function Assert-DmManagedDeployment($Manager) {
    Assert-DmManagementLock $Manager
    $config = Read-DmManagedDeployment $Manager $Manager.Deployment $Manager.DeploymentHash
    if ((Get-DmFileHash $Manager.Active) -ne $config.warSha256) {
        throw 'Active ROOT.war differs from the managed deployment. Inspect the deployment before continuing.'
    }
    $Manager.Config = $config
}

function Open-DmManagement {
    param([string]$CatalinaBase, [string]$JavaHome, [string]$StorageRoot, [string]$BackupRoot,
        [string]$CandidateWar, [string[]]$AdditionalBackupPaths = @())

    $storage = Get-DmLocalDeploymentPath $StorageRoot
    $backups = Get-DmLocalDeploymentPath $BackupRoot
    $directory = Find-DmOperations $storage $backups
    if (-not $directory) { return }
    Assert-DmExternalDirectory $directory 'Management directory'
    $base = Get-DmLocalDeploymentPath $CatalinaBase
    $candidate = Get-DmLocalDeploymentPath $CandidateWar
    $additional = @(foreach ($path in $AdditionalBackupPaths) { Get-DmLocalDeploymentPath $path })
    Assert-DmDisjointDeploymentPaths (@($directory, $base, $storage, $backups, $candidate) + $additional)
    $lockFile = Get-DmLocalDeploymentPath (Join-Path $directory 'operation.lock')
    # Open only. Even a failed -CheckOnly must leave all records untouched.
    $lock = [IO.File]::Open($lockFile, 'Open', 'Read', 'None')
    try {
        $deployment = Join-Path $directory 'deployment.json'
        $manager = [pscustomobject]@{
            Directory = $directory; Lock = $lock; Deployment = $deployment
            Runtime = Join-Path $directory 'runtime.json'
            Base = $base; Storage = $storage; JavaHome = Get-DmLocalDeploymentPath $JavaHome
            OwnerSid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
            Active = Get-DmLocalDeploymentPath (Join-Path $base 'webapps/ROOT.war')
            DeploymentHash = Get-DmFileHash $deployment; Config = $null
        }
        Assert-DmManagedDeployment $manager
        if ($manager.Config.candidateWar -eq $candidate) { throw 'The desktop build must not be the managed WAR pin.' }
        return $manager
    } catch {
        $lock.Dispose()
        throw
    }
}

# Publish complete JSON only. Replacement preserves the existing file's ACL.
function Set-DmManagementFile([string]$Path, [string]$PreviousHash, [scriptblock]$WritePending) {
    $pending = "$Path.pending"
    if ($null -ne (Get-DmDeploymentItem $pending)) { throw "Pending management write: $pending" }
    & $WritePending $pending
    if ($PreviousHash) {
        if ((Get-DmFileHash $Path) -ne $PreviousHash) { throw "Management file changed: $Path" }
        $written = Get-DmFileHash $pending
        try {
            [IO.File]::Replace($pending, $Path, [NullString]::Value)
        } catch {
            # A sharing violation can leave our complete staging file behind.
            # Only discard this attempt when both files are still identifiable.
            if ((Get-DmFileHash $Path) -eq $PreviousHash -and (Get-DmFileHash $pending) -eq $written) {
                [IO.File]::Delete($pending)
            }
            throw
        }
    } else {
        [IO.File]::Move($pending, $Path)
    }
}

function Set-DmManagedEnvironment($Manager, $Environment, $Launch) {
    # Mirror the DM-only operator in the child process. Do not inherit another
    # launch token, JVM overrides, player settings or database credentials.
    foreach ($name in 'JRE_HOME', 'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS', 'JAVA_OPTS',
            'CATALINA_OPTS', 'CATALINA_TMPDIR', 'CATALINA_LOGGING_CONFIG', 'LOGGING_MANAGER', 'JSSE_OPTS',
            'CLASSPATH', 'DND_DB_USERNAME', 'DND_DB_PASSWORD', 'DND_STORAGE_ROOT') {
        $null = $Environment.Remove($name)
    }
    foreach ($name in @($Environment.Keys)) {
        if ($name -like 'DND_PLAYER_*') { $null = $Environment.Remove($name) }
    }
    $Environment['CATALINA_HOME'] = $Manager.Base
    $Environment['CATALINA_BASE'] = $Manager.Base
    $Environment['JAVA_HOME'] = $Manager.JavaHome
    $Environment['DND_STORAGE_ROOT'] = $Manager.Storage
    if ($Launch) { $Environment['CATALINA_OPTS'] = "-Ddndtool.launch.id=$($Launch.Runtime.launchId)" }
}

function Assert-DmLaunchIdentity($Manager, $Runtime, $Instance) {
    $ids = [regex]::Matches($Instance.CommandLine, '(?:^|\s)"?-Ddndtool\.launch\.id=[^\s]*')
    $ticks = $Instance.CreationDate.ToUniversalTime().Ticks
    if ($Runtime.ownerSid -ne $Manager.OwnerSid -or $Runtime.catalinaBase -ne $Manager.Base -or
            $Runtime.executable -ne (Join-Path $Manager.JavaHome 'bin/java.exe') -or
            $Instance.ExecutablePath -ne $Runtime.executable -or $Runtime.launchId -cnotmatch '^[0-9a-f]{32}$' -or
            $ids.Count -ne 1 -or $ids[0].Value.Trim() -cne "-Ddndtool.launch.id=$($Runtime.launchId)" -or
            [long]$Runtime.launchAfterUtcTicks -le 0 -or $ticks -lt [long]$Runtime.launchAfterUtcTicks -or
            ($Runtime.PSObject.Properties['warSha256'] -and $Runtime.warSha256 -ne $Manager.Config.warSha256)) {
        throw 'Tomcat launch identity does not match runtime.json.'
    }
}

function Assert-DmManagedRuntime($Manager, $Instance) {
    if ($null -eq $Manager) {
        if ($null -ne $Instance -and $Instance.CommandLine -match '-Ddndtool\.launch\.id=') {
            throw 'The running Tomcat is managed but its operations directory was not found.'
        }
        return
    }
    Assert-DmManagementLock $Manager
    $file = Get-DmDeploymentItem $Manager.Runtime
    if ($null -eq $Instance) {
        if ($null -ne $file) { throw 'Stale runtime.json. Verify that the managed instance is stopped before recovery.' }
        return
    }
    if ($null -eq $file -or $file.PSIsContainer) { throw 'Running Tomcat has no runtime.json.' }
    $runtime = Get-Content -Raw -LiteralPath $file.FullName | ConvertFrom-Json
    Assert-DmLaunchIdentity $Manager $runtime $Instance
    if ($null -eq $runtime.processId -or $Instance.ProcessId -ne $runtime.processId -or
            $Instance.CreationDate.ToUniversalTime().Ticks -ne [long]$runtime.creationUtcTicks) {
        throw 'Tomcat PID or creation time does not match runtime.json.'
    }
}

function New-DmManagedLaunch($Manager) {
    Assert-DmManagedDeployment $Manager
    Assert-DmManagedRuntime $Manager $null
    $runtime = [pscustomobject]@{
        processId = $null; creationUtcTicks = $null
        launchAfterUtcTicks = [DateTime]::UtcNow.Ticks.ToString()
        launchId = [guid]::NewGuid().ToString('N')
        executable = Join-Path $Manager.JavaHome 'bin/java.exe'
        catalinaBase = $Manager.Base; ownerSid = $Manager.OwnerSid; warSha256 = $Manager.Config.warSha256
    }
    Set-DmManagementFile $Manager.Runtime '' { param($pending) Write-DmDeploymentRecord $pending $runtime }
    return [pscustomobject]@{ Runtime = $runtime; Hash = Get-DmFileHash $Manager.Runtime }
}

function Complete-DmManagedLaunch($Manager, $Launch, $Instance) {
    Assert-DmManagementLock $Manager
    $runtime = $Launch.Runtime
    Assert-DmLaunchIdentity $Manager $runtime $Instance
    $runtime.processId = $Instance.ProcessId
    $runtime.creationUtcTicks = $Instance.CreationDate.ToUniversalTime().Ticks.ToString()
    Set-DmManagementFile $Manager.Runtime $Launch.Hash { param($pending) Write-DmDeploymentRecord $pending $runtime }
}

function Clear-DmStoppedRuntime($Manager, [string]$RuntimeHash) {
    Assert-DmManagementLock $Manager
    if ((Get-DmFileHash $Manager.Runtime) -ne $RuntimeHash) { throw 'runtime.json changed during shutdown.' }
    [IO.File]::Delete($Manager.Runtime)
}

function Assert-DmManagedInstall($Manager, $Paths) {
    $directory = Find-DmOperations $Paths.StorageRoot $Paths.BackupRoot
    if (-not $directory -and $null -eq $Manager) { return }
    if ($null -eq $Manager -or $Manager.Directory -ne $directory -or
            $Manager.Base -ne $Paths.CatalinaBase -or $Manager.Storage -ne $Paths.StorageRoot) {
        throw 'Use the locked Tomcat management context for this installation.'
    }
    Assert-DmDisjointDeploymentPaths (@($directory, $Paths.BackupRoot, $Paths.CandidateWar) + $Paths.AdditionalBackupPaths)
    Assert-DmManagedRuntime $Manager $null
    Assert-DmManagedDeployment $Manager
}

function Save-DmDeploymentChange($Manager, $Record) {
    $previous = Join-Path $Record.backup 'previous-management.json'
    $next = Join-Path $Record.backup 'next-management.json'
    $oldHash = Copy-DmVerifiedDeploymentItem (Get-DmDeploymentItem $Manager.Deployment) $previous
    if ($oldHash -ne $Manager.DeploymentHash) { throw 'Deployment changed while backing up the management record.' }
    $config = Read-DmManagedDeployment $Manager $previous $oldHash
    $config.warSha256 = $Record.candidateSha256
    $config.candidateWar = $Record.candidateWar
    $config.backup = $Record.backup
    Write-DmDeploymentRecord $next $config
    return [ordered]@{
        directory = $Manager.Directory; previousSha256 = $oldHash; nextSha256 = Get-DmFileHash $next
    }
}

function Assert-DmChangeOwner($Manager, $Record, [switch]$BeforeRollback) {
    if ($null -eq $Manager -or $Manager.Directory -ne $Record.management.directory -or
            $Manager.Active -ne $Record.activeWar -or $Manager.Storage -ne $Record.storageRoot) {
        throw 'Missing or mismatched management context for the deployment.'
    }
    Assert-DmManagedRuntime $Manager $null
    $current = Get-DmFileHash $Manager.Deployment
    if ($current -notin @($Record.management.previousSha256, $Record.management.nextSha256)) {
        throw 'The managed deployment changed independently. Keep Tomcat stopped for inspection.'
    }
    if ($BeforeRollback) {
        $previous = Join-Path $Record.backup 'previous-management.json'
        $config = Read-DmManagedDeployment $Manager $previous $Record.management.previousSha256
        if ($config.warSha256 -ne $Record.previousWarSha256) { throw 'Previous management and WAR hashes disagree.' }
    }
}

function Set-DmDeploymentChange($Manager, $Record, [switch]$Rollback) {
    Assert-DmChangeOwner $Manager $Record
    if ($Rollback) {
        $snapshot = Join-Path $Record.backup 'previous-management.json'
        $hash = $Record.management.previousSha256
        $warHash = $Record.previousWarSha256
    } else {
        $snapshot = Join-Path $Record.backup 'next-management.json'
        $hash = $Record.management.nextSha256
        $warHash = $Record.candidateSha256
    }
    $config = Read-DmManagedDeployment $Manager $snapshot $hash
    if ($config.warSha256 -ne $warHash -or (Get-DmFileHash $Manager.Active) -ne $warHash) {
        throw 'Management snapshot and active WAR do not match.'
    }
    if ((Get-DmFileHash $Manager.Deployment) -ne $hash) {
        $expected = if ($Rollback) { $Record.management.nextSha256 } else { $Record.management.previousSha256 }
        Set-DmManagementFile $Manager.Deployment $expected {
            param($pending)
            if ((Copy-DmVerifiedDeploymentItem (Get-DmDeploymentItem $snapshot) $pending) -ne $hash) {
                throw 'Invalid staged Tomcat deployment record.'
            }
        }
    }
    $Manager.DeploymentHash = $hash
    Assert-DmManagedDeployment $Manager
}
