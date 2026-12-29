# 部署

这里描述外部 Tomcat 10.1 的 SQLite ROOT 应用部署。实际停启服务、替换 WAR、变更设备
信任和防火墙均由获授权的操作者执行。

## 1. 构建候选

应用版本按[版本号规范](../CONTRIBUTING.md#应用版本号)确定。在仓库根从对应版本的源码生成 `target/dnd-tool-se-0.20.0.war`。
按[测试指南](testing.md)选取受影响的应用测试和模组检查。应用结果可复用时，或本次只改规则包时，
运行 `mvn -DskipTests package`。旧输出可能影响候选时，在打包命令中加入 `clean`。

交付可运行模组变更时，用候选 WAR 执行受影响的作者场景，核对实际加载的组合和 ZIP 身份。
应用与模组一并改动时，先完成定向应用验证及候选构建，再用新 WAR 执行这些场景。
记录各项实际使用的命令、制品和结果。

按 [WAR 审计方法](testing.md#6-war-审计)记录候选字节数、SHA-256 和 ZIP 条目数。核对
生产描述符、Servlet 和 Filter、SQLite JDBC、结构 JSON、五个规则原包、对应的 `bundled-members.tsv` 身份清单和 Host/玩家
静态资源。逐项核对交付类与源码、实际依赖以及清单，审计退役的运行与来源适配器、SQL、离线工具、MySQL 驱动及旧路由。复核资源和配置差量中的秘密、外部容器配置、日志、备份及私有战役资料。[原数据保管](database.md#迁移合同)

候选须通过[无 MySQL 采用验收](testing.md#mysql-free-acceptance)，包括空 Maven 库解析、真实 WAR 启动、两个环境间打开完整文件和原工作库恢复。正式替换按本页备份与回滚流程处理，旧库保管见[数据库说明](database.md)。

<a id="isolated-war-candidate"></a>

### 隔离外部 Tomcat 候选

使用全新 Tomcat 10.1 发行包和私有的一次性 base、运行根、证据目录。启动前核对 8080、
8005 及启用玩家时的 8443 空闲。Windows 使用[原生候选工具](testing.md#原生-windows-外部-tomcat-候选验收)。
Linux 在环境 A 运行以下准备步骤。变量分别填入干净 Tomcat 解压目录、JDK 目录、审计后 WAR 的
绝对路径；其余目录均在本地 POSIX 文件系统。以本次测试账号执行，使用该账号的干净启动环境。

```bash
set -eu
umask 077
: "${clean_tomcat_home:?}" "${candidate_java_home:?}" "${candidate_war:?}"
for candidate_input in "$clean_tomcat_home" "$candidate_java_home" "$candidate_war"; do
  case "$candidate_input" in /*) ;; *) exit 1 ;; esac
done
test -x "$clean_tomcat_home/bin/catalina.sh"
test -x "$candidate_java_home/bin/java"
test -f "$candidate_war"
candidate_dir="$(mktemp -d)"
candidate_shutdown="$(python3 -c 'import secrets; print(secrets.token_hex(32))')"
export CATALINA_HOME="$clean_tomcat_home" JAVA_HOME="$candidate_java_home"
export CATALINA_BASE="$candidate_dir/base"
export DND_STORAGE_ROOT="$candidate_dir/storage"
mkdir -p "$CATALINA_BASE"/{conf/Catalina/localhost,logs,temp,webapps,work,lib}
mkdir -p "$candidate_dir"/{home,evidence}
cp "$CATALINA_HOME"/conf/{web.xml,catalina.properties,logging.properties} "$CATALINA_BASE/conf/"
cp "$candidate_war" "$CATALINA_BASE/webapps/ROOT.war"
printf '<Context />\n' > "$CATALINA_BASE/conf/context.xml"
printf '<Context />\n' > "$CATALINA_BASE/conf/Catalina/localhost/ROOT.xml"
cat > "$CATALINA_BASE/conf/server.xml" <<XML
<Server port="8005" address="127.0.0.1" shutdown="$candidate_shutdown">
  <Service name="Catalina">
    <Connector address="127.0.0.1" port="8080" protocol="HTTP/1.1" connectionTimeout="20000" maxPostSize="16778240" />
    <Engine name="Catalina" defaultHost="localhost">
      <Host name="localhost" appBase="webapps" unpackWARs="true" autoDeploy="false" deployOnStartup="true" />
    </Engine>
  </Service>
</Server>
XML
unset candidate_shutdown
export CATALINA_OPTS="-Duser.home=\"$candidate_dir/home\""
cmp -s "$candidate_war" "$CATALINA_BASE/webapps/ROOT.war"
sha256sum "$candidate_war" "$CATALINA_BASE/webapps/ROOT.war"
"$CATALINA_HOME/bin/catalina.sh" run
```

核对复制前后摘要，再从另一终端检查监听和就绪。正常停机使用同一 home/base 的
`catalina.sh stop`，待进程和端口退出。做中断验收时，用实际 Java 进程的启动参数、
PID 和启动时间确认准确 base，再终止该候选进程。Windows 用候选工具的 Status/Stop
核对进程身份。变动 Context、环境变量和 JVM 参数前停止一次性实例，保留旧运行根及
已有证据，按[启动分支](testing.md#mysql-free-acceptance)准备新夹具。
[Tomcat 安装与启动](https://tomcat.apache.org/tomcat-10.1-doc/setup.html)

退役验收记录两侧实际启动命令、类加载来源与连接尝试。JDK 可加 `-Xlog:class+load=info`
并保留启动标准输出。A 可在前述 `catalina.sh run` 前加
`strace -ff -e trace=connect -o "$candidate_dir/evidence/connect"`。B 可在隔离虚拟机上
用获授权的管理员终端运行以下追踪，Tomcat 仍以测试运行账号启动。

```powershell
netsh trace show status
netsh trace start provider=Microsoft-Windows-TCPIP provider=Microsoft-Windows-Winsock-AFD report=disabled persistent=no "tracefile=$traceFile"
# 从另一个终端启动候选，完成就绪检查及本次业务后正常停止。
netsh trace stop
netsh trace convert "input=$traceFile" "output=$traceText" dump=XML report=no
```

为每次追踪选择新证据路径，保持已存在的追踪会话。将 Bash 的 `$closed_port` 或 PowerShell
的 `$closedPort` 设为已确认未监听的环回端口，执行以下探针。预期连接失败，并在追踪中看见
连接尝试。A 使用独立 strace 输出前缀，B 在同一 ETW 追踪中按探针 PID 核对。

```bash
strace -ff -e trace=connect -o "$candidate_dir/evidence/control-connect" \
  curl --noproxy '*' --connect-timeout 2 "http://127.0.0.1:${closed_port}/"
```

```powershell
curl.exe --noproxy '*' --connect-timeout 2 "http://127.0.0.1:${closedPort}/"
```

按候选 Java PID 和运行时段核对实际事件，排除数据库
驱动加载及未知目标连接；正常健康探针、候选 HTTPS 和停止命令的环回流量单独标明。
无法观测启动或连接尝试时保留对应证据缺口。追踪不替代产物、配置及启动调用链检查。
[Windows 网络追踪](https://learn.microsoft.com/en-us/windows-server/administration/windows-commands/netsh-trace) ·
[Winsock 事件与进程对应](https://learn.microsoft.com/en-us/windows/win32/winsock/control-of-winsock-tracing)

## 2. 存储前提

确认 Tomcat 的实际运行账号、[私有根和文件系统](configuration.md#sqlite-当前应用存储配置)、
锁和已有残留。Windows 使用本地固定 NTFS 私有目录。按[原生 Windows 候选验收](testing.md#原生-windows-外部-tomcat-候选验收)
验证进程中断恢复。活动部署更换前先保管已有数据库、完整战役文件和外部配置。

## 3. 外部配置

WAR 自带 SQLite JDBC，启动无需 JNDI 数据源、MySQL 服务或 Connector/J。默认存储根为
实际 Tomcat 运行账号的 `${user.home}/.dndtool/campaigns`。需要改根时给 Tomcat 进程设置
绝对路径 `DND_STORAGE_ROOT`，或在 `%CATALINA_BASE%\conf\Catalina\localhost\ROOT.xml`
提供优先的[外部 Context 参数](../config/tomcat/ROOT.xml.example)。检查无效覆盖时的就绪错误，
保留真实根和残留供处理。从旧配置切换时保管完整旧 Context 和启动配置，当前 Context
使用 SQLite 参数及所需的其他外部容器设置。

DM Connector 固定绑定 `127.0.0.1:8080`，shutdown listener 同样限 loopback。按
[配置合同](configuration.md#web-connector)设置容器、JVM 和表单解析限制。完整文件导入
另由应用强制限制为 16 MiB。[setenv 示例](../config/tomcat/setenv.bat.example)仅在
批处理启动方式使用。Windows 服务直接读取服务配置。

### 可选玩家 HTTPS 入口

玩家 HTTPS 默认关闭。确需启用时，先完成候选准备、可回滚替换和 Host 基线验收，再按批准的
网络边界配置独立 HTTPS。

1. 选定私有、链路本地或用于隔离验收的 loopback IPv4 和固定端口 `8443`，按
   [玩家请求边界](configuration.md#可选玩家-https-原型配置)填写两项应用参数。
2. 使用[独立 Connector 示例](../config/tomcat/player-https-connector.xml.example)及
   SAN 准确包含该 IPv4 的证书。将 PKCS12 私钥库和口令保管在 Git/WAR 外，由受控启动
   环境提供占位符。实际玩家设备须信任该证书的颁发者。
3. 仅为选定私有网络上的 HTTPS 端口配置所需防火墙访问。DM Connector 继续只监听
   `127.0.0.1:8080`。
4. 用实际桌面和移动设备执行[玩家验收矩阵](design/v2/player-participation.md#验收与采用门)。
   核对证书信任、目标地址、两设备授权隔离、权限撤销和重连查证。
5. 关闭时移除相应应用参数、HTTPS Connector 和防火墙规则，保管运行及完整文件。

隔离 WAR 验收使用 `127.0.0.1:8443`，单独准备空白根和停止状态的候选 base。用 JDK
`keytool -genkeypair` 生成短期 PKCS12 测试证书，设置 `-ext SAN=ip:127.0.0.1`。将
示例 Connector 放在该 base 的 `server.xml` 中，与 DM Connector 同属一个 `Service`。
在候选 Java 上加入 `-Dorg.apache.tomcat.util.digester.PROPERTY_SOURCE=org.apache.tomcat.util.digester.EnvironmentPropertySource`，
从测试启动环境设置 `DND_PLAYER_BIND_ADDRESS=127.0.0.1`、`DND_PLAYER_ORIGIN=https://127.0.0.1:8443`、
`DND_PLAYER_KEYSTORE` 和 `DND_PLAYER_KEYSTORE_PASSWORD`。Linux 使用 `CATALINA_OPTS` 补 JVM
参数，Windows 候选工具从临时 `JDK_JAVA_OPTIONS` 读取。检查实际监听后，按[玩家参与验证](testing.md#玩家参与原型验证)
使用该测试证书和对应浏览器工具。

### 自动化部署身份

无人值守部署身份 `dnd-tool-deployer` 只需读候选、写仓库外回滚目录、控制指定的
Tomcat 服务、替换该服务的 ROOT WAR 与展开目录、读取最新日志和本地端口状态。
实际 Tomcat 运行身份拥有受管根所需的私有权限。MySQL 维护、账号和库的权限按数据库
合同单独授予。

## 4. 可回滚替换

使用 Windows [桌面启动器](#windows-dm-launcher)时，先执行 `-CheckOnly`。
直接调用 [`Install-DmWar`](../tools/storage/dm-war-deployment.ps1) 的维护脚本应在停机前
调用同一文件中的 `Resolve-DmDeploymentPaths`，传入实际的 `CandidateWar`、`CatalinaBase`、
`StorageRoot`、`BackupRoot` 和可选的 `AdditionalBackupPaths`。把返回的路径参数传给安装器，
安装时会重新校验。使用[受管的 DM 实例](#windows-managed-tomcat)时，优先由桌面启动器完成换包。
直接维护需在确认管理脚本已停止实例后，用同一组路径和 `JavaHome` 调用 `Open-DmManagement`，
核对返回的管理目录，并把管理对象传给 `Install-DmWar -Management`。在 `AssertStopped` 中复查
进程和端口，结束时在 `finally` 释放管理对象的 `Lock`，再调用管理脚本启动。

1. 停止目标 Tomcat，确认 Java 进程和该实例的 8005、8080 以及已启用的 8443 退出。
2. 备份活动 `webapps\ROOT.war`、完整 `webapps\ROOT`、ROOT Context、`server.xml`
   和启动配置，记录原本不存在的对象。仓库外整体保管该实例实际使用的 SQLite 根，
   包括规则库原包及账本、全部运行库和 journal、保存文件、准备和清理材料。
3. 核对目标路径，移除旧展开目录，将审计过的候选复制到 `webapps\ROOT.war`。
   核对候选和活动 WAR 的 SHA-256，并检查目标 context 的配套配置。
4. 使用同一配置和运行账号启动目标实例，然后按下节验收。

## 5. 启动与验收

检查最新启动日志、目标 Java 进程和 listener。8080 及 shutdown listener 只监听
loopback。应用启用了玩家入口时核对精确 8443 地址，并执行设备验收。

| 请求 | 预期 |
| --- | --- |
| `GET /health` | `200`，UTF-8 纯文本 `OK` |
| `GET /`、`GET /host` | `303`，转到 `/host/storage` |
| `GET /host/storage` | `200`，战役桌与资源正常加载 |
| `GET /api/host/storage/state` | 读取活动运行、可见保存文件及残留状态 |
| `GET /api/host/storage/readiness` | `mode=SQLITE`。IDLE/ACTIVE 返回 `200` 和 `ready=true`，阻断、残留或存储根故障返回 `503` 和稳定代码 |
| 错误 Host、`localhost`、`::1` 访问 DM 路由 | `404` |
| DM Connector 上的 `/player`、`/api/player/*` | `404` |
| `GET /api/host/diagnostics/database`、`GET /display`、`GET /api/public/state` | `404` |

只读与拒绝路径由 `tools/storage/verify-war-http.cjs` 复验。涉及 UI 的候选验证桌面
和窄屏主要流程及控制台。业务写入使用经授权的隔离根和可恢复样本。

`STORAGE_RECOVERY_REQUIRED` 需在战役桌显式恢复或精确放弃相应 run。
单个损坏的独立保存文件在列表标为不可用，健康的运行或空闲根仍可通过就绪检查。
就绪检查和故障排查保留原材料，按[配置](configuration.md#sqlite-当前应用存储配置)和
[运行合同](storage-vitality-loop.md)处理其他返回类别。

### 日常打开与关闭

将 `http://127.0.0.1:8080` 保存为书签。受管的 Windows 实例用[桌面启动器或管理脚本](#windows-managed-tomcat)
启动，日常停机用管理脚本。独立的 Windows 交互启动使用已配置的
`CATALINA_HOME`、`CATALINA_BASE`、`JAVA_HOME` 和对应的 `startup.bat`；
服务方式使用已配置的服务。需要结束运行时在战役桌执行 END，核对保存完成和空闲状态，
再操作 `shutdown.bat` 或停止服务。直接关浏览器或服务后，原 run 按残留流程处理。

<a id="windows-dm-launcher"></a>

### Windows 桌面启动 DM 工作台

对使用 `startup.bat` 的交互式安装，可创建 Windows 桌面快捷方式（`.lnk`）。目标程序选 PowerShell 7.3 或更高版本的 `pwsh.exe`，使用下列参数，将各路径换成本机的绝对路径。Tomcat 安装目录同时用作 `CATALINA_BASE`，其 ROOT Context 应明确指定实际的 `DND_STORAGE_ROOT`。WAR 审计使用 Python 3.11 或更高版本和项目要求的 JDK。

```text
-NoLogo -NoProfile -File "<项目目录>\tools\storage\start-dm.ps1" -CatalinaBase "<Tomcat 目录>" -JavaHome "<JDK 目录>" -BackupRoot "<仓库外备份目录>" -Python "<Python 解释器>" -Desktop
```

换包时默认备份活动 WAR、展开的 ROOT、完整战役根和整个 `conf` 目录。启动器还会备份
`bin` 下的 `setenv.bat`、`startup.bat`、`shutdown.bat` 和 `catalina.bat`。
本次备份目录内 `deployment.json` 的 `originals` 记录各项的原路径、备份路径和是否存在。

`-AdditionalBackupPaths` 只接收独立的外部文件或目录。若玩家证书保存在 Tomcat 目录外，
可加上 `-AdditionalBackupPaths "<证书目录>"`。Tomcat 目录、战役根、仓库外备份目录、候选 WAR
和每个额外路径两两不得相同或互相包含。若提示 `Overlapping WAR deployment paths`，
先核对报错中的两条路径。移除重复指定的内置备份项，或为备份选择独立目录。

在 PowerShell 终端将 `-Desktop` 换成 `-CheckOnly`，可只读核对候选和活动 WAR 的 SHA-256、
`UpdateRequired`、战役根、`HasRunEntries`、`WillResetStorage`、实例和玩家监听状态。
即使两个 WAR 相同，预检也会检查备份路径。实际换包在停机前执行相同检查。
预检不创建备份，不执行 WAR 内容审计或停启操作。实例停止时没有 HTTP 就绪结果。

启动器按当前 `pom.xml` 选择 `target` 顶层的指定构建产物。先打包并核对选中的文件，子目录里的候选需要单独确认并发布到这个位置。启动器不编译源码。**判断换包只看 WAR 的 SHA-256**，相同版本号重新打包也可能触发更新。哈希相同时复用已运行的实例，或在停止时启动它，保留全部进度。

换包前，正在运行的工作台必须报告 `IDLE`。有活动战役时先保存并结束，遇到残留时先用已安装的版本处理。启动器审计候选，在实例停止后按上面的流程完整备份应用、配置和存储根，再安装并核对哈希。默认保留战役根，停机时发现 `runs` 非空会拦截普通换包。

**换包即清空的验收环境**可在已获授权的快捷方式中追加以下参数。该设置对以后每次换包持续生效，包括没有活动 WAR 的首次安装。

```text
-ResetStorageOnUpdate "<允许清空的战役根绝对路径>"
```

路径必须和外部 ROOT Context 的实际战役根相符，与备份目录互不包含且同属一个本地 NTFS 卷。启用后，停机时原有的未结束运行、全部保存、本机选档标签 `save-metadata/` 和自定义规则库都会随整个根移出，应用从新的私有空目录启动。同版本重新打包也可能改变 WAR 哈希并触发换包。请先用 `-CheckOnly` 核对目标及本次是否会清空。配置和证书保持原位。更改授权范围或停止自动清空时，修改或移除快捷方式中的这个参数。

启动器最多等待 5 分钟供 Tomcat 展开应用并就绪，工作台通过 HTTP 检查后打开 `http://127.0.0.1:8080/host/storage`。遇到需要恢复的战役，由 DM 在页面上选择下一步。当前网卡没有配置的玩家地址时，DM 仍可使用本机工作台，玩家 HTTPS 入口在对应网络上可用时再行核对。

<a id="windows-managed-tomcat"></a>

### Windows 受管的 DM 实例

使用外部 `tomcat.ps1` 管理的 `DM_ONLY` 实例时，将私有的 `operations` 目录放在战役根或备份根的同级。
管理目录和固定 WAR 所在的备份目录都必须在 Git 工作区外。不要将管理目录加入额外备份路径。
启动器识别该目录中的管理脚本、记录、待写文件或锁，使用已有的 `operation.lock` 与管理脚本互斥。
它只读写协议文件，不执行发现的脚本。未发现这些标记时走独立启动流程。
受管实例没有玩家 Connector。若预检未显示 `Managed=True`，或发现多个管理目录、记录缺失、锁被占用、
未完成写入或身份不符，停止操作并核对目录、运行账号和实例。不要通过移动管理目录绕开检查。

| 对象 | 核对方式 |
| --- | --- |
| `operations/deployment.json` | `schema=1`，核对模式、Windows SID、Tomcat、JDK 与战役根。记录的 `candidateWar` 是 `backup` 内的固定副本，其 SHA-256 和活动 `ROOT.war` 都须等于 `warSha256`。 |
| 项目 `target` 下的 WAR | 它是下次桌面换包的候选。换包成功后，管理记录指向本次私有备份中的 `candidate.war`，先前的固定副本保留。清理备份时保留当前和仍需回滚的固定副本。 |
| `operations/runtime.json` | 启动前记录本次独有的 `launchId` 和最早启动时间。核对 Java、实例目录、账号以及进程参数中的启动标识后补齐 PID 和创建时间。桌面启动还记录 WAR 摘要。正常停机确认进程和监听均退出后才移除运行记录。 |

`-CheckOnly` 同时显示 `PinnedWar`、`PinnedSha256` 和 `RuntimeRecorded`。受管实例运行时，
检查 `RuntimeRecorded=True`、PID、监听和就绪状态，停机时应无 PID 和运行记录。
桌面启动会清理子进程继承的 Java 选项、数据库和玩家配置，设置实例目录、JDK、战役根和
`-Ddndtool.launch.id`。本机 `setenv.bat` 应保留传入的 `CATALINA_OPTS` 中唯一的启动标识。
管理脚本的
`Status` 可能为已验证的启动补写 PID，且不核验 WAR 摘要。只读检查用桌面预检。
发现残留或不完整的运行记录时先核对进程、端口和启动日志。确定实例已退出后，
由获授权的管理脚本 `Stop` 完成清理。不要手工填 PID 或把旧记录用于另一次启动。

## 6. 回滚

桌面启动器将每次更换的原路径、备份位置及 WAR 哈希写入备份目录的 `deployment.json`。替换期间，Tomcat 根目录的 `.dm-war-deployment-pending.json` 记录同一组路径。看到该标记时，保持实例停止，按记录核对活动 WAR、展开目录、备份和暂存的旧应用。恢复到选定的完整部署并核验哈希后，再移走标记并启动。

受管换包还在备份目录保留 `previous-management.json` 和 `next-management.json`，
对应摘要在备份清单的 `management` 中。应用及可选的战役根切换完成后才发布新管理记录。
安装期间失败时，启动器确认仍停机后尝试一起还原应用和原管理记录。
外部管理脚本的 `Start` 不检查桌面换包标记。存在中断标记或 `.pending` 文件时，先处理现场，禁止直接启动。
若应用已启动过、发现新的展开目录、记录被独立改写或旧固定副本损坏，先保管现场并人工核对。
手工回退需独占管理锁并保持停机，另存失败包的展开目录，恢复匹配的旧应用，
再用经校验的 `previous-management.json` 恢复 `operations/deployment.json`。
确认旧固定副本、活动 WAR 和原记录中的 `warSha256` 一致，
处理完待写文件与标记后释放锁，用管理脚本重新启动并确认生成新的运行记录。
回滚不会改写项目的 `target`。若预检仍显示 `UpdateRequired=True`，双击快捷方式会再次尝试换包。

若记录中 `resetStorage` 为真，`storage` 是逐文件校验的备份，`previous-storage` 是切换时移出的原目录（原本存在时）。检查 `storageRoot`、`previousStorage` 和 `emptyStorage` 的实际位置。安装期间异常会尝试一并恢复应用和原目录，发现新根已有内容时停止自动恢复。启动后的故障按下述人工恢复流程处理。

停止实例并保管失败候选及日志。在仓库外另外保管当前 SQLite 根，恢复相匹配的旧 WAR、
展开目录、外部配置和已有备份，按恢复版本的合同校验活动 WAR 哈希和数据库或存储根。
跨应用版本时使用该版本支持的数据，避免用旧程序解释新格式的文件和残留。
SQLite 数据恢复须独立授权，按[同版恢复流程](backup-and-restore.md#sqlite-完整文件与同版恢复)执行。
