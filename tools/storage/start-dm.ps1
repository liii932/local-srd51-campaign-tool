#requires -Version 7.3
[CmdletBinding()]
param(
    [Parameter(Mandatory)][string]$CatalinaBase,
    [Parameter(Mandatory)][string]$JavaHome,
    [Parameter(Mandatory)][string]$BackupRoot,
    [string]$Python = 'python',
    [string[]]$AdditionalBackupPaths = @(),
    [ValidateNotNullOrEmpty()][string]$ResetStorageOnUpdate,
    [switch]$CheckOnly,
    [switch]$NoBrowser,
    [switch]$Desktop
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$dmUrl = 'http://127.0.0.1:8080/host/storage'

function Read-DmXml([string]$Path) {
    try {
        $document = [Xml.XmlDocument]::new()
        $document.XmlResolver = $null
        $document.Load($Path)
        return $document
    } catch {
        throw "Cannot read the Tomcat XML configuration at $Path. Check the file and its permissions."
    }
}

function Read-DmNetworkConfiguration {
    $server = (Read-DmXml (Join-Path $CatalinaBase 'conf\server.xml')).DocumentElement
    if ($server.Name -cne 'Server' -or $server.GetAttribute('port') -ne '8005' -or
        $server.GetAttribute('address') -ne '127.0.0.1' -or
        $server.GetAttribute('portOffset') -notin @('', '0') -or
        [string]::IsNullOrWhiteSpace($server.GetAttribute('shutdown'))) {
        throw 'Configure the Tomcat shutdown port as 127.0.0.1:8005.'
    }
    $services = @($server.SelectNodes('./Service'))
    $hosts = @($server.SelectNodes('./Service/Engine/Host'))
    if ($services.Count -ne 1 -or $hosts.Count -ne 1 -or
        $hosts[0].ParentNode.GetAttribute('name') -ne 'Catalina' -or
        $hosts[0].ParentNode.GetAttribute('defaultHost') -ne 'localhost' -or
        $hosts[0].GetAttribute('name') -ne 'localhost' -or
        $hosts[0].GetAttribute('appBase') -ne 'webapps' -or
        $hosts[0].GetAttribute('xmlBase') -ne '' -or
        $hosts[0].GetAttribute('autoDeploy') -ne 'false' -or
        $hosts[0].GetAttribute('deployOnStartup') -eq 'false' -or
        $hosts[0].SelectNodes('./Context').Count -ne 0) {
        throw 'Use the documented localhost Host, external ROOT Context and deploy-on-startup configuration.'
    }

    $connectors = @($server.SelectNodes('./Service/Connector'))
    $dm = @($connectors | Where-Object { $_.GetAttribute('port') -eq '8080' })
    $player = @($connectors | Where-Object { $_.GetAttribute('port') -eq '8443' })
    if ($dm.Count -ne 1 -or $dm[0].GetAttribute('address') -ne '127.0.0.1' -or
        $dm[0].GetAttribute('SSLEnabled') -notin @('', 'false') -or
        $dm[0].GetAttribute('scheme') -notin @('', 'http') -or
        $player.Count -gt 1 -or $connectors.Count -ne ($dm.Count + $player.Count)) {
        throw 'Configure the loopback DM HTTP connector on port 8080 and, if used, the player HTTPS connector on port 8443.'
    }
    if ($player.Count -eq 0) { return }
    if ($player[0].GetAttribute('SSLEnabled') -ne 'true' -or
        $player[0].GetAttribute('scheme') -ne 'https') {
        throw 'The player connector on port 8443 requires HTTPS.'
    }
    $address = $player[0].GetAttribute('address')
    if ($address -ceq '${DND_PLAYER_BIND_ADDRESS}') {
        # Read only the bind address. The batch file may also load private TLS material.
        $address = $env:DND_PLAYER_BIND_ADDRESS
        $setenv = Join-Path $CatalinaBase 'bin\setenv.bat'
        if (Test-Path -LiteralPath $setenv -PathType Leaf) {
            foreach ($line in [IO.File]::ReadLines($setenv)) {
                if ($line -match '^\s*@?set\s+(?:"DND_PLAYER_BIND_ADDRESS=([^"]*)"|DND_PLAYER_BIND_ADDRESS=([^\s]+))\s*$') {
                    $address = $Matches[1] + $Matches[2]
                }
            }
        }
    }
    $ip = $null
    if (-not [Net.IPAddress]::TryParse($address, [ref]$ip) -or
        $ip.AddressFamily -ne [Net.Sockets.AddressFamily]::InterNetwork -or $ip.ToString() -cne $address) {
        throw 'Set the player binding to a literal IPv4 address in server.xml, setenv.bat or the launch environment.'
    }
    $octets = $ip.GetAddressBytes()
    if (-not ($octets[0] -in @(10, 127) -or
        ($octets[0] -eq 172 -and $octets[1] -ge 16 -and $octets[1] -le 31) -or
        ($octets[0] -eq 192 -and $octets[1] -eq 168) -or
        ($octets[0] -eq 169 -and $octets[1] -eq 254))) {
        throw 'The player binding must be a private, link-local or loopback IPv4 address.'
    }
    return $address
}

function Get-DmStorageRoot {
    $context = (Read-DmXml (Join-Path $CatalinaBase 'conf\Catalina\localhost\ROOT.xml')).DocumentElement
    if ($context.Name -cne 'Context' -or $context.HasAttribute('docBase')) {
        throw 'Use the external ROOT Context for webapps\ROOT.war.'
    }
    $roots = @($context.SelectNodes('./Parameter[@name="DND_STORAGE_ROOT"]'))
    if ($roots.Count -ne 1 -or $roots[0].GetAttribute('override') -ne 'false' -or
        -not [IO.Path]::IsPathFullyQualified($roots[0].GetAttribute('value')) -or
        $roots[0].GetAttribute('value').Contains('${')) {
        throw 'Set DND_STORAGE_ROOT to the actual absolute storage path in the external ROOT.xml with override="false".'
    }
    return [IO.Path]::GetFullPath($roots[0].GetAttribute('value'))
}

function Get-DmCatalinaArgument([string]$CommandLine, [ValidateSet('base', 'home')][string]$Property) {
    $prefix = '-Dcatalina\.' + $Property + '='
    $pattern = '(?i)(?:^|\s)(?:"{0}([^"]+)"|{0}"([^"]+)"|{0}([^"\s]+))(?=\s|$)' -f $prefix
    $matches = [regex]::Matches($CommandLine, $pattern)
    foreach ($match in $matches) {
        $value = $match.Groups[1].Value + $match.Groups[2].Value + $match.Groups[3].Value
        if ([IO.Path]::IsPathFullyQualified($value)) {
            [IO.Path]::TrimEndingDirectorySeparator([IO.Path]::GetFullPath($value))
        }
    }
}

function Get-DmInstance {
    $processes = @(Get-CimInstance Win32_Process -Filter "Name = 'java.exe' OR Name = 'javaw.exe' OR Name = 'tomcat10.exe' OR Name = 'tomcat10w.exe'" |
        Where-Object { $null -ne $_.CommandLine -and $CatalinaBase -in @(Get-DmCatalinaArgument $_.CommandLine base) })
    if ($processes.Count -eq 0) { return }
    if ($processes.Count -ne 1) { throw 'Multiple processes claim this Catalina base. Identify the processes before using the launcher.' }
    $instance = $processes[0]
    $bases = @(Get-DmCatalinaArgument $instance.CommandLine base)
    $homes = @(Get-DmCatalinaArgument $instance.CommandLine home)
    if ($bases.Count -ne 1 -or $homes.Count -ne 1 -or $homes[0] -ne $CatalinaBase -or
        $instance.ExecutablePath -ne $javaExecutable -or
        $instance.CommandLine -cnotmatch '\sorg\.apache\.catalina\.startup\.Bootstrap\s+start\s*$' -or
        $null -eq $instance.CreationDate) {
        throw "PID $($instance.ProcessId) claims this Catalina base but does not match its Java batch startup. Inspect that process."
    }
    $owner = Invoke-CimMethod -InputObject $instance -MethodName GetOwnerSid
    if ($owner.ReturnValue -ne 0 -or $owner.Sid -ne $ownerSid) {
        throw "PID $($instance.ProcessId) runs under another Windows account. Use the account that owns this Tomcat instance."
    }
    return $instance
}

function Test-DmSameProcess($First, $Second) {
    return $null -ne $First -and $null -ne $Second -and $First.ProcessId -eq $Second.ProcessId -and
        $First.CreationDate -eq $Second.CreationDate
}

function Get-DmListeners {
    Get-NetTCPConnection -State Listen | Where-Object { $_.LocalPort -in @(8005, 8080, 8443) }
}

function Test-DmPlayerAddressAvailable {
    return $playerAddress -and @((Get-NetIPAddress -AddressFamily IPv4) |
        Where-Object { $_.IPAddress -eq $playerAddress -and $_.AddressState -in @('Preferred', 'Deprecated') }).Count -gt 0
}

function Test-DmListeners($Instance, $Listeners = @(Get-DmListeners)) {
    $expected = @{ 8005 = '127.0.0.1'; 8080 = '127.0.0.1'; 8443 = $playerAddress }
    foreach ($listener in $Listeners) {
        $port = [int]$listener.LocalPort
        if ($null -eq $Instance -or $listener.OwningProcess -ne $Instance.ProcessId -or
            $listener.LocalAddress -ne $expected[$port]) {
            throw "Unexpected listener on $($listener.LocalAddress):$port (PID $($listener.OwningProcess)). Inspect that listener before continuing."
        }
    }
    if ($null -eq $Instance) { return $false }
    $required = @(8005, 8080)
    if (Test-DmPlayerAddressAvailable) { $required += 8443 }
    foreach ($port in $expected.Keys) {
        $count = @($Listeners | Where-Object LocalPort -eq $port).Count
        if ($count -gt 1) { throw "Multiple listeners claim the same configured connector on port $port." }
        if ($count -eq 0 -and $port -in $required) { return $false }
    }
    return $true
}

function Assert-DmStopped {
    if ($null -ne (Get-DmInstance)) { throw 'The configured Tomcat instance is still running.' }
    $null = Test-DmListeners $null
}

function Invoke-DmGet([string]$Path) {
    return Invoke-WebRequest -Uri "http://127.0.0.1:8080$Path" -NoProxy -MaximumRedirection 0 `
        -TimeoutSec 3 -SkipHttpErrorCheck
}

function Get-DmReadiness {
    try {
        $response = Invoke-DmGet '/api/host/storage/readiness'
        $body = $response.Content | ConvertFrom-Json -AsHashtable
        if ($body['mode'] -ceq 'SQLITE' -and $body['state'] -cmatch '^[A-Z_]+$') {
            return [pscustomobject]@{
                State = $body['state']
                Usable = ($response.StatusCode -eq 200 -and $body['ready'] -is [bool] -and $body['ready'] -and
                    $body['state'] -cin @('IDLE', 'ACTIVE'))
                RecoveryRequired = ($response.StatusCode -eq 503 -and $body['state'] -ceq 'RESIDUAL' -and
                    $body['code'] -ceq 'STORAGE_RECOVERY_REQUIRED')
                Code = if ($body['code'] -cmatch '^[A-Z0-9_]+$') { $body['code'] }
            }
        }
    } catch { }
    return $null
}

function Assert-DmIdle($Readiness) {
    if ($null -ne $Readiness -and $Readiness.Usable -and $Readiness.State -ceq 'IDLE') { return }
    if ($null -ne $Readiness -and $Readiness.State -ceq 'ACTIVE') {
        throw "战役进行中。请在 $dmUrl 保存并结束战役，再双击桌面快捷方式更新。"
    }
    if ($null -ne $Readiness -and $Readiness.RecoveryRequired) {
        throw "有一场战役等待恢复。请先在 $dmUrl 处理，再双击桌面快捷方式更新。"
    }
    throw "The currently running DM table did not confirm IDLE. Check $dmUrl or inspect the Tomcat logs."
}

function Invoke-DmBatch([ValidateSet('startup.bat', 'shutdown.bat')][string]$Batch, $Launch) {
    $start = [Diagnostics.ProcessStartInfo]::new()
    $start.FileName = Join-Path ([Environment]::SystemDirectory) 'cmd.exe'
    $start.Arguments = "/d /v:off /c bin\$Batch <NUL >NUL 2>&1"
    $start.WorkingDirectory = $CatalinaBase
    $start.CreateNoWindow = $true
    $start.UseShellExecute = $false
    $start.Environment['CATALINA_BASE'] = $CatalinaBase
    $start.Environment['CATALINA_HOME'] = $CatalinaBase
    $start.Environment['JAVA_HOME'] = $JavaHome
    $null = $start.Environment.Remove('JRE_HOME')
    if ($management) {
        Set-DmManagedEnvironment $management $start.Environment $Launch
    }
    $process = [Diagnostics.Process]::Start($start)
    try {
        if (-not $process.WaitForExit(30000) -or $process.ExitCode -ne 0) {
            throw "$Batch did not complete successfully. Inspect the Tomcat logs before retrying."
        }
    } finally {
        $process.Dispose()
    }
}

function Stop-DmForUpdate($Instance) {
    $process = [Diagnostics.Process]::GetProcessById($Instance.ProcessId)
    try {
        if ([Math]::Abs($process.StartTime.ToUniversalTime().Ticks -
            $Instance.CreationDate.ToUniversalTime().Ticks) -ge 10 -or
            -not (Test-DmSameProcess $Instance (Get-DmInstance)) -or -not (Test-DmListeners $Instance)) {
            throw 'Tomcat process or listener identity changed before shutdown.'
        }
        Assert-DmIdle (Get-DmReadiness)
        if (-not (Test-DmSameProcess $Instance (Get-DmInstance)) -or -not (Test-DmListeners $Instance)) {
            throw 'Tomcat process or listener identity changed before shutdown.'
        }
        if ($management) {
            Assert-DmManagedDeployment $management
            $runtimeHash = Get-DmFileHash $management.Runtime
            Assert-DmManagedRuntime $management $Instance
        }
        Invoke-DmBatch 'shutdown.bat'
        if (-not $process.WaitForExit(30000)) { throw 'Tomcat shutdown timed out. Inspect the Tomcat logs before retrying.' }
    } finally {
        $process.Dispose()
    }
    Assert-DmStopped
    if ($management) { Clear-DmStoppedRuntime $management $runtimeHash }
}

function Wait-DmHttp($Instance, $Launch) {
    $deadline = [DateTime]::UtcNow.AddMinutes(5)
    $readiness = $null
    do {
        # Sample listeners first so a newly opened socket never gets paired with a stale process snapshot.
        $listeners = @(Get-DmListeners)
        $current = Get-DmInstance
        if ($null -ne $Instance -and -not (Test-DmSameProcess $Instance $current)) {
            throw 'The expected Tomcat process exited or changed. Inspect the latest Tomcat logs.'
        }
        if ($null -ne $current) {
            if ($Launch) {
                Complete-DmManagedLaunch $management $Launch $current
                $Launch = $null
            }
            Assert-DmManagedRuntime $management $current
            $Instance = $current
        }
        if (Test-DmListeners $Instance $listeners) {
            $readiness = Get-DmReadiness
            if ($null -ne $readiness -and ($readiness.Usable -or $readiness.RecoveryRequired)) {
                $httpReady = $false
                try {
                    $health = Invoke-DmGet '/health'
                    $page = Invoke-DmGet '/host/storage'
                    $httpReady = $health.StatusCode -eq 200 -and $health.Content -ceq 'OK' -and
                        $page.StatusCode -eq 200 -and $page.Content.Contains('host-storage.js')
                } catch { }
                if ($httpReady -and (Test-DmSameProcess $Instance (Get-DmInstance)) -and (Test-DmListeners $Instance)) {
                    return $readiness
                }
            }
            if ($null -ne $readiness -and -not ($readiness.Usable -or $readiness.RecoveryRequired)) {
                throw "The DM table reports $($readiness.State) $($readiness.Code). Inspect the Tomcat and storage logs."
            }
        }
        Start-Sleep -Milliseconds 400
    } while ([DateTime]::UtcNow -lt $deadline)
    throw 'The expected listeners and DM HTTP endpoints did not become ready. Inspect the Tomcat logs and configured player address.'
}

try {
    if (-not $IsWindows) { throw 'Run the DM launcher from native Windows PowerShell 7.' }
    . (Join-Path $PSScriptRoot 'dm-war-deployment.ps1')
    $projectRoot = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '..\..'))
    $CatalinaBase = Get-DmLocalDeploymentPath $CatalinaBase
    $JavaHome = Get-DmLocalDeploymentPath $JavaHome
    $javaExecutable = Join-Path $JavaHome 'bin\java.exe'
    $ownerSid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    # The ports are shared across Windows sessions, including different Catalina bases.
    $operationLock = [Threading.Mutex]::new($false, 'Global\DndTool-DmLauncher-8005-8080-8443')
    $lockHeld = $false
    $management = $null
    try {
        try {
            $lockHeld = $operationLock.WaitOne(0)
        } catch [Threading.AbandonedMutexException] {
            $lockHeld = $true
        }
        if (-not $lockHeld) { throw '另一个 DM 启动窗口正在检查或启动 Tomcat，请等待该窗口完成。' }
        foreach ($path in @($javaExecutable, (Join-Path $CatalinaBase 'bin\startup.bat'),
            (Join-Path $CatalinaBase 'bin\shutdown.bat'), (Join-Path $CatalinaBase 'bin\bootstrap.jar'))) {
            if (-not (Test-Path -LiteralPath $path -PathType Leaf)) { throw "Required Java or Tomcat file is missing: $path" }
        }
        $pending = Join-Path $CatalinaBase '.dm-war-deployment-pending.json'
        if ($null -ne (Get-DmDeploymentItem $pending)) {
            throw "An interrupted deployment is recorded at $pending. Inspect the record and follow the documented recovery procedure."
        }
        $playerAddress = Read-DmNetworkConfiguration
        $storageRoot = Get-DmStorageRoot
        $candidateWar = Get-DmLocalDeploymentPath (Get-DmCandidateWar -ProjectRoot $projectRoot)
        if (-not $CheckOnly) { Write-Host "本次启动使用 $candidateWar" }
        $management = Open-DmManagement -CatalinaBase $CatalinaBase -JavaHome $JavaHome -StorageRoot $storageRoot `
            -BackupRoot $BackupRoot -CandidateWar $candidateWar -AdditionalBackupPaths $AdditionalBackupPaths
        if ($management -and $playerAddress) { throw 'The managed DM_ONLY installation cannot use a player connector.' }
        $activeWar = Get-DmLocalDeploymentPath (Join-Path $CatalinaBase 'webapps\ROOT.war')
        $candidateHash = (Get-FileHash -LiteralPath $candidateWar -Algorithm SHA256).Hash
        $activeHash = if (Test-Path -LiteralPath $activeWar -PathType Leaf) {
            (Get-FileHash -LiteralPath $activeWar -Algorithm SHA256).Hash
        }
        $updateRequired = $candidateHash -ne $activeHash
        if ($CheckOnly -or $updateRequired) {
            $deploymentPaths = Resolve-DmDeploymentPaths -CandidateWar $candidateWar -CatalinaBase $CatalinaBase `
                -StorageRoot $storageRoot -BackupRoot $BackupRoot -AdditionalBackupPaths $AdditionalBackupPaths
        }
        $resetStorage = Test-DmStorageReset $storageRoot $ResetStorageOnUpdate $BackupRoot $candidateHash $activeHash
        if ($resetStorage) {
            Assert-DmDisjointDeploymentPaths @($storageRoot, $projectRoot, $CatalinaBase, $JavaHome)
            Assert-DmStorageUpdate $storageRoot $true
        }
        $listeners = @(Get-DmListeners)
        $instance = Get-DmInstance
        Assert-DmManagedRuntime $management $instance
        $bindingsReady = Test-DmListeners $instance $listeners
        $readiness = if ($bindingsReady) { Get-DmReadiness }
        $addressAvailable = Test-DmPlayerAddressAvailable
        if ($playerAddress -and -not $addressAvailable) {
            Write-Warning "当前网卡没有已配置的玩家地址 $playerAddress。DM 可使用本机工作台，玩家暂时无法通过 HTTPS 加入。"
        }
        if ($CheckOnly) {
            [pscustomobject]@{
                CandidateWar = $candidateWar
                CandidateSha256 = $candidateHash
                ActiveSha256 = $activeHash
                UpdateRequired = $updateRequired
                Managed = $null -ne $management
                PinnedWar = if ($management) { $management.Config.candidateWar }
                PinnedSha256 = if ($management) { $management.Config.warSha256 }
                RuntimeRecorded = $null -ne $management -and $null -ne $instance
                StorageRoot = $storageRoot
                ResetStorageOnUpdate = [bool]$ResetStorageOnUpdate
                WillResetStorage = $resetStorage
                HasRunEntries = Test-DmRunEntries $storageRoot
                ProcessId = if ($null -ne $instance) { $instance.ProcessId }
                ListenersReady = $bindingsReady
                Readiness = $readiness
                PlayerAddress = $playerAddress
                PlayerAddressAvailable = $addressAvailable
                PlayerListenerReady = $addressAvailable -and $bindingsReady -and
                    @($listeners | Where-Object LocalPort -eq 8443).Count -eq 1
            }
            return
        }

        if ($updateRequired) {
            if ($null -ne $instance) { Assert-DmIdle $readiness }
            Assert-DmStorageUpdate $storageRoot $resetStorage
            if ($resetStorage) {
                Write-Warning "检测到新包。备份完成后将清空战役根 $storageRoot，包括运行、保存文件和自定义规则库。"
            }
            Write-Host '项目 WAR 已变化，正在审计候选文件。'
            $auditedHash = Test-DmCandidateWar -ProjectRoot $projectRoot -CandidateWar $candidateWar -Python $Python -JavaHome $JavaHome
            if ($auditedHash -ne $candidateHash) {
                throw 'The candidate WAR changed during the launcher checks. Retry after the build has finished.'
            }
            if ($null -ne $instance) { Stop-DmForUpdate $instance }
            $instance = $null
            Assert-DmStopped
            Install-DmWar @deploymentPaths -ExpectedHash $auditedHash -AssertStopped { Assert-DmStopped } `
                -ResetStorageOnUpdate $ResetStorageOnUpdate -Management $management
        } else {
            Write-Host '已安装相同的 WAR，保留本次战役和存档。'
        }
        $launch = $null
        if ($null -eq $instance) {
            Assert-DmStopped
            if ((Get-FileHash -LiteralPath $activeWar -Algorithm SHA256).Hash -ne $candidateHash) {
                throw 'The installed ROOT.war does not match the selected candidate. Inspect the deployment before starting Tomcat.'
            }
            Write-Host '正在启动 Tomcat，工作台就绪后即可使用。'
            if ($management) { $launch = New-DmManagedLaunch $management }
            Invoke-DmBatch 'startup.bat' $launch
        }
        $readiness = Wait-DmHttp $instance $launch
        if ($management) {
            Assert-DmManagedDeployment $management
            $running = Get-DmInstance
            if ($null -eq $running) { throw 'Managed Tomcat exited after readiness.' }
            Assert-DmManagedRuntime $management $running
        }
        if ((Get-FileHash -LiteralPath $activeWar -Algorithm SHA256).Hash -ne $candidateHash) {
            throw '启动后 ROOT.war 与候选包不一致，请核对部署记录。'
        }
        if ($readiness.RecoveryRequired) { Write-Warning '上次战役需要恢复，请在 DM 工作台处理。' }
        if (-not $NoBrowser) { Start-Process $dmUrl }
        Write-Host "DM 工作台 $dmUrl ($($readiness.State)) · WAR $($candidateHash.Substring(0,12))"
        if (-not $playerAddress) { Write-Host '玩家入口未配置。' }
        elseif (Test-DmPlayerAddressAvailable) { Write-Host "请用玩家设备验证 HTTPS $($playerAddress):8443 的证书和邀请。" }
    } finally {
        if ($management) { $management.Lock.Dispose() }
        if ($lockHeld) { $operationLock.ReleaseMutex() }
        $operationLock.Dispose()
    }
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    if ($Desktop -and -not $CheckOnly) { $null = Read-Host '按回车关闭窗口' }
    exit 1
}
