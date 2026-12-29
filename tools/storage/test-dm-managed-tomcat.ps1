#requires -Version 7.3
# Offline NTFS fixtures. Never invoke a controller, batch file, real Java process or HTTP endpoint.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. (Join-Path $PSScriptRoot 'dm-war-deployment.ps1')

function Assert-Blocked([scriptblock]$Action, [string]$Reason) {
    try { & $Action } catch {
        if ($_.Exception.Message -notlike "*$Reason*") { throw }
        return
    }
    throw "Expected rejection: $Reason"
}

function New-TestProcess($Launch) {
    [pscustomobject]@{
        ProcessId = 12345; CreationDate = [DateTime]::UtcNow
        ExecutablePath = $Launch.Runtime.executable
        CommandLine = ('java "-Dcatalina.base={0}" "-Dcatalina.home={0}" -Ddndtool.launch.id={1} ' -f $base, $Launch.Runtime.launchId) +
            'org.apache.catalina.startup.Bootstrap start'
    }
}

function Invoke-TestPreflight($Observed) {
    # Only the current test's private copy uses these in-memory Windows and HTTP responses.
    function Get-CimInstance { if ($Observed) { $Observed } }
    function Invoke-CimMethod { [pscustomobject]@{ ReturnValue = 0; Sid = $original.ownerSid } }
    function Get-NetTCPConnection {
        if ($Observed) {
            foreach ($port in 8005, 8080) {
                [pscustomobject]@{ LocalPort = $port; LocalAddress = '127.0.0.1'; OwningProcess = $Observed.ProcessId }
            }
        }
    }
    function Invoke-WebRequest {
        [pscustomobject]@{ StatusCode = 200; Content = '{"mode":"SQLITE","state":"IDLE","ready":true}' }
    }
    $errors = [IO.StringWriter]::new()
    $stderr = [Console]::Error
    try {
        [Console]::SetError($errors)
        $result = & $entry -CatalinaBase $base -JavaHome $java -BackupRoot $backups -CheckOnly
        if (-not $? -or $errors.ToString().Length) { throw $errors.ToString().Trim() }
        return $result
    } finally {
        [Console]::SetError($stderr)
        $errors.Dispose()
    }
}

function Assert-TestDeployment([string]$ExpectedHash, [string]$ExpectedPin) {
    $actual = Get-Content -Raw -LiteralPath $deployment | ConvertFrom-Json
    if ($actual.candidateWar -ne $ExpectedPin -or $actual.warSha256 -ne $ExpectedHash -or
            (Get-DmFileHash $actual.candidateWar) -ne $ExpectedHash -or (Get-DmFileHash $active) -ne $ExpectedHash -or
            (Get-DmFileHash $oldPin) -ne $original.warSha256 -or [IO.File]::ReadAllText($save) -cne 'progress' -or
            (Test-Path -LiteralPath $runtimeFile) -or (Test-Path -LiteralPath "$base\.dm-war-deployment-pending.json")) {
        throw 'Inconsistent WAR, management record, runtime or storage after transition.'
    }
}

$fixture = [IO.Directory]::CreateTempSubdirectory('dm-managed-test-').FullName
$manager = $null
try {
    $root = Get-DmLocalDeploymentPath $fixture
    $base = Join-Path $root 'tomcat'
    $storage = Join-Path $root 'campaigns'
    $save = Join-Path $storage 'saves/checkpoint'
    $backups = Join-Path $root 'backups'
    $operations = Join-Path $root 'operations'
    $deployment = Join-Path $operations 'deployment.json'
    $runtimeFile = Join-Path $operations 'runtime.json'
    $java = Join-Path $root 'test jdk'
    $project = Join-Path $root 'project'
    $build = Join-Path $project 'target/desktop.war'
    $entry = Join-Path $project 'tools/storage/start-dm.ps1'
    $active = Join-Path $base 'webapps/ROOT.war'
    $expanded = Join-Path $base 'webapps/ROOT'
    $oldPin = Join-Path $backups 'first/candidate/ROOT.war'
    foreach ($dir in @($expanded, "$base\bin", "$storage\runs", "$storage\saves", (Split-Path $oldPin), $operations,
            "$base\conf\Catalina\localhost", "$java\bin", (Split-Path $entry), (Split-Path $build))) {
        [void][IO.Directory]::CreateDirectory($dir)
    }
    foreach ($file in 'startup.bat', 'shutdown.bat', 'bootstrap.jar') { [IO.File]::WriteAllText("$base\bin\$file", '') }
    [IO.File]::WriteAllText("$java\bin\java.exe", '')
    [IO.File]::WriteAllText("$project\pom.xml", '<project xmlns="http://maven.apache.org/POM/4.0.0">' +
        '<artifactId>desktop</artifactId><version>1</version><packaging>war</packaging><build><finalName>desktop</finalName></build></project>')
    [IO.File]::WriteAllText("$base\conf\server.xml", '<Server address="127.0.0.1" port="8005" shutdown="offline">' +
        '<Service><Connector address="127.0.0.1" port="8080"/><Engine name="Catalina" defaultHost="localhost">' +
        '<Host name="localhost" appBase="webapps" autoDeploy="false"/></Engine></Service></Server>')
    [IO.File]::WriteAllText("$base\conf\Catalina\localhost\ROOT.xml", '<Context><Parameter name="DND_STORAGE_ROOT" ' +
        'override="false" value="' + [Security.SecurityElement]::Escape($storage) + '"/></Context>')
    foreach ($helper in 'dm-war-deployment.ps1', 'dm-managed-tomcat.ps1') {
        Copy-Item -LiteralPath (Join-Path $PSScriptRoot $helper) -Destination (Split-Path $entry)
    }
    $launcher = [IO.File]::ReadAllText((Join-Path $PSScriptRoot 'start-dm.ps1'))
    $mutex = 'Global\DndTool-DmLauncher-8005-8080-8443'
    if (-not $launcher.Contains($mutex)) { throw 'Cannot isolate the desktop mutex.' }
    [IO.File]::WriteAllText($entry, $launcher.Replace($mutex, ('Local\dm-test-' + [guid]::NewGuid().ToString('N'))))
    [IO.File]::WriteAllText($build, 'second')
    [IO.File]::WriteAllText($oldPin, 'first')
    [IO.File]::WriteAllText($active, 'first')
    [IO.File]::WriteAllText("$expanded\sentinel", 'first')
    [IO.File]::WriteAllText($save, 'progress')
    $inputs = @{ CatalinaBase = $base; StorageRoot = $storage; BackupRoot = $backups; CandidateWar = $build }
    if ($null -ne (Open-DmManagement @inputs -JavaHome $java)) { throw 'An empty directory enabled management.' }
    [IO.File]::WriteAllText("$operations\operation.lock", '')
    Assert-Blocked { Open-DmManagement @inputs -JavaHome $java } 'Missing deployment file'
    $original = [ordered]@{
        schema = 1; mode = 'DM_ONLY'; catalinaBase = $base; javaHome = $java; storageRoot = $storage
        ownerSid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
        candidateWar = $oldPin; warSha256 = Get-DmFileHash $oldPin; backup = "$backups\first"
    }
    Write-DmDeploymentRecord $deployment $original
    $oldMetadata = Get-DmFileHash $deployment
    $newHash = Get-DmFileHash $build
    $stopped = Invoke-TestPreflight $null
    if (-not $stopped.Managed -or $stopped.RuntimeRecorded -or -not $stopped.UpdateRequired -or
            $stopped.PinnedSha256 -ne $original.warSha256 -or $stopped.CandidateSha256 -ne $newHash) {
        throw 'Incorrect stopped desktop preflight.'
    }
    Assert-Blocked { Open-DmManagement @inputs -JavaHome "$root\other" } 'identity mismatch'
    Assert-Blocked { Open-DmManagement @inputs -JavaHome $java -AdditionalBackupPaths $deployment } 'Overlapping'
    foreach ($parent in $operations, $original.backup) {
        $git = Join-Path $parent '.git'
        [IO.File]::WriteAllText($git, 'fixture')
        Assert-Blocked { Open-DmManagement @inputs -JavaHome $java } 'outside Git checkouts'
        [IO.File]::Delete($git)
    }
    foreach ($file in @("$deployment.pending", "$runtimeFile.pending")) {
        [IO.File]::WriteAllText($file, 'unfinished')
        Assert-Blocked { Open-DmManagement @inputs -JavaHome $java } 'Incomplete management write'
        if ([IO.File]::ReadAllText($file) -cne 'unfinished') { throw 'Pending record modified.' }
        [IO.File]::Delete($file)
    }
    [IO.File]::WriteAllText($oldPin, 'different')
    Assert-Blocked { Open-DmManagement @inputs -JavaHome $java } 'Pinned WAR'
    [IO.File]::WriteAllText($oldPin, 'first')
    [IO.File]::WriteAllText($active, 'different')
    Assert-Blocked { Open-DmManagement @inputs -JavaHome $java } 'Active ROOT.war'
    [IO.File]::WriteAllText($active, 'first')
    $manager = Open-DmManagement @inputs -JavaHome $java
    try {
        $second = [IO.File]::Open("$operations\operation.lock", 'OpenOrCreate', 'ReadWrite', 'None')
        $second.Dispose()
        throw 'Operator acquired the lock held by the desktop.'
    } catch [IO.IOException] { }
    Assert-Blocked { Install-DmWar @inputs -ExpectedHash $newHash -AssertStopped {} } 'locked Tomcat'
    Assert-TestDeployment $original.warSha256 $oldPin

    $launch = New-DmManagedLaunch $manager
    $environment = [Diagnostics.ProcessStartInfo]::new().Environment
    foreach ($key in 'CATALINA_OPTS', 'JAVA_TOOL_OPTIONS', 'DND_DB_PASSWORD', 'DND_PLAYER_BIND_ADDRESS', 'JRE_HOME') {
        $environment[$key] = 'unexpected'
    }
    Set-DmManagedEnvironment $manager $environment $launch
    if ($environment['CATALINA_OPTS'] -cne "-Ddndtool.launch.id=$($launch.Runtime.launchId)" -or
            $environment['DND_STORAGE_ROOT'] -ne $storage -or $environment['JAVA_HOME'] -ne $java -or
            $environment['CATALINA_BASE'] -ne $base -or $environment['CATALINA_HOME'] -ne $base -or
            ($environment.Keys -match '^(JAVA_TOOL_OPTIONS|DND_DB_PASSWORD|DND_PLAYER_.*|JRE_HOME)$')) {
        throw 'Managed start inherited unexpected settings or missed the launch identity.'
    }
    Set-DmManagedEnvironment $manager $environment $null
    if ($environment.ContainsKey('CATALINA_OPTS')) { throw 'Shutdown inherited a launch token.' }
    $instance = New-TestProcess $launch
    Assert-Blocked { Assert-DmManagedRuntime $manager $instance } 'PID or creation time'
    Assert-Blocked { Assert-DmManagedRuntime $null $instance } 'operations directory was not found'
    $other = New-TestProcess $launch
    $other.CommandLine += ' -Ddndtool.launch.id=extra'
    Assert-Blocked { Complete-DmManagedLaunch $manager $launch $other } 'launch identity'
    Complete-DmManagedLaunch $manager $launch $instance
    Assert-DmManagedRuntime $manager $instance
    Assert-Blocked { Assert-DmManagedRuntime $manager $null } 'Stale runtime'
    Assert-Blocked { Install-DmWar @inputs -ExpectedHash $newHash -AssertStopped {} -Management $manager } 'Stale runtime'
    $other = $instance.PSObject.Copy()
    $other.CreationDate = $instance.CreationDate.AddSeconds(1)
    Assert-Blocked { Assert-DmManagedRuntime $manager $other } 'PID or creation time'
    $other = $instance.PSObject.Copy()
    $other.CommandLine = $instance.CommandLine.Replace($launch.Runtime.launchId, [guid]::NewGuid().ToString('N'))
    Assert-Blocked { Assert-DmManagedRuntime $manager $other } 'launch identity'
    # The external operator's runtime has the same identity fields, without the optional desktop hash.
    $running = Get-Content -Raw -LiteralPath $runtimeFile | ConvertFrom-Json
    $originalRuntime = Get-DmFileHash $runtimeFile
    $running.warSha256 = $newHash
    [IO.File]::WriteAllText($runtimeFile, ($running | ConvertTo-Json))
    Assert-Blocked { Assert-DmManagedRuntime $manager $instance } 'launch identity'
    $running.PSObject.Properties.Remove('warSha256')
    [IO.File]::WriteAllText($runtimeFile, ($running | ConvertTo-Json))
    Assert-DmManagedRuntime $manager $instance
    $manager.Lock.Dispose()
    $before = Get-DmFileHash $runtimeFile
    $check = Invoke-TestPreflight $instance
    Assert-Blocked { Invoke-TestPreflight $other } 'launch identity'
    Assert-Blocked { Invoke-TestPreflight $null } 'Stale runtime'
    if (-not $check.Managed -or -not $check.RuntimeRecorded -or $check.PinnedWar -ne $oldPin -or
            $check.ProcessId -ne $instance.ProcessId -or -not $check.ListenersReady -or $check.Readiness.State -ne 'IDLE' -or
            (Get-DmFileHash $runtimeFile) -ne $before -or (Get-DmFileHash $deployment) -ne $oldMetadata) {
        throw 'Desktop preflight changed or misidentified the operator instance.'
    }
    $manager = Open-DmManagement @inputs -JavaHome $java
    Assert-Blocked { Clear-DmStoppedRuntime $manager $originalRuntime } 'runtime.json changed'
    Clear-DmStoppedRuntime $manager (Get-DmFileHash $runtimeFile)
    Assert-Blocked { Assert-DmManagedRuntime $manager $instance } 'no runtime.json'

    $install = $inputs.Clone()
    $install.ExpectedHash = $newHash
    $install.Management = $manager
    $install.AssertStopped = {}
    Install-DmWar @install
    $backup = $manager.Config.backup
    $record = Get-Content -Raw -LiteralPath (Join-Path $backup 'deployment.json') | ConvertFrom-Json
    $pin = Join-Path $backup 'candidate.war'
    if ($record.management.previousSha256 -ne $oldMetadata -or $record.management.nextSha256 -ne (Get-DmFileHash $deployment) -or
            (Get-DmFileHash "$backup\previous-management.json") -ne $oldMetadata -or
            (Get-DmFileHash "$backup\next-management.json") -ne (Get-DmFileHash $deployment)) {
        throw 'Rollback metadata does not identify both management snapshots.'
    }
    [IO.File]::WriteAllText($build, 'third')
    Assert-TestDeployment $newHash $pin
    $manager.Lock.Dispose()
    Assert-Blocked { New-DmManagedLaunch $manager } 'exclusive Tomcat management lock'
    $manager = Open-DmManagement @inputs -JavaHome $java
    $restart = New-DmManagedLaunch $manager
    if ($restart.Runtime.launchId -eq $launch.Runtime.launchId -or $restart.Runtime.warSha256 -ne $newHash) {
        throw 'Restart reused a stale identity or WAR.'
    }
    $nextInstance = New-TestProcess $restart
    Complete-DmManagedLaunch $manager $restart $nextInstance
    Assert-DmManagedRuntime $manager $nextInstance
    Assert-Blocked { Restore-DmPreviousDeployment $record $manager } 'Stale runtime'
    Clear-DmStoppedRuntime $manager (Get-DmFileHash $runtimeFile)
    Assert-Blocked { Restore-DmPreviousDeployment $record } 'management context'
    $unmanaged = $record.PSObject.Copy()
    $unmanaged.management = $null
    Assert-Blocked { Restore-DmPreviousDeployment $unmanaged } 'Missing management snapshot'
    [void][IO.Directory]::CreateDirectory($expanded)
    Assert-Blocked { Restore-DmPreviousDeployment $record $manager } 'expanded ROOT changed'
    Assert-TestDeployment $newHash $pin
    [IO.Directory]::Delete($expanded)
    [IO.File]::WriteAllText($oldPin, 'damaged')
    Assert-Blocked { Restore-DmPreviousDeployment $record $manager } 'Pinned WAR'
    [IO.File]::WriteAllText($oldPin, 'first')
    $newMetadata = [IO.File]::ReadAllBytes($deployment)
    [IO.File]::AppendAllText($deployment, ' ')
    Assert-Blocked { Restore-DmPreviousDeployment $record $manager } 'changed independently'
    [IO.File]::WriteAllBytes($deployment, $newMetadata)
    Assert-TestDeployment $newHash $pin
    Restore-DmPreviousDeployment $record $manager
    Assert-TestDeployment $original.warSha256 $oldPin
    if ((Get-DmFileHash $deployment) -ne $oldMetadata -or [IO.File]::ReadAllText("$expanded\sentinel") -cne 'first') {
        throw 'Rollback did not restore the exact management record and expanded application.'
    }
    $restored = New-DmManagedLaunch $manager
    if ($restored.Runtime.launchId -in @($launch.Runtime.launchId, $restart.Runtime.launchId) -or
            $restored.Runtime.warSha256 -ne $original.warSha256) { throw 'Stale identity after rollback.' }
    $restoredInstance = New-TestProcess $restored
    Complete-DmManagedLaunch $manager $restored $restoredInstance
    Assert-DmManagedRuntime $manager $restoredInstance
    Clear-DmStoppedRuntime $manager (Get-DmFileHash $runtimeFile)

    # A reader can deny replacement after the isolated storage swap.
    [IO.File]::WriteAllText($build, 'second')
    $install.Management = $manager
    $reader = [IO.File]::Open($deployment, 'Open', 'Read', 'Read')
    try {
        Assert-Blocked { Install-DmWar @install -ResetStorageOnUpdate $storage } 'previous deployment is in place'
    } finally { $reader.Dispose() }
    Assert-TestDeployment $original.warSha256 $oldPin
    if (Test-Path -LiteralPath "$deployment.pending") { throw 'Failed publish blocked management recovery.' }

    # Also inject a failure after both files were published and exercise the real recovery path.
    & {
        $publish = ${function:Set-DmDeploymentChange}
        function Set-DmDeploymentChange($Manager, $Record, [switch]$Rollback) {
            & $publish $Manager $Record -Rollback:$Rollback
            if (-not $Rollback) { throw 'Injected post-publication failure' }
        }
        Assert-Blocked { Install-DmWar @install } 'Injected post-publication failure*previous deployment is in place'
    }
    Assert-TestDeployment $original.warSha256 $oldPin
    if ((Get-DmFileHash $deployment) -ne $oldMetadata -or (Get-DmFileHash $pin) -ne $newHash) {
        throw 'Automatic recovery lost a management snapshot or rewrote an earlier pin.'
    }
} finally {
    if ($manager) { $manager.Lock.Dispose() }
    $target = Get-DmLocalDeploymentPath $fixture
    if ($target -ne $fixture -or [IO.Path]::GetDirectoryName($target) -ne [IO.Path]::TrimEndingDirectorySeparator([IO.Path]::GetTempPath()) -or
            -not [IO.Path]::GetFileName($target).StartsWith('dm-managed-test-') -or
            (Get-ChildItem -LiteralPath $target -Recurse -Force -Attributes ReparsePoint)) {
        throw 'Unexpected test cleanup path.'
    }
    Remove-Item -LiteralPath $target -Recurse -Force
}
Write-Host 'Managed DM launcher offline checks passed.'
