# 配置

生产应用使用 SQLite。运行配置属于外部 Tomcat。仓库提供无凭据的示例。

## SQLite 当前应用存储配置

存储根按以下顺序选择。

1. Servlet context 的 `DND_STORAGE_ROOT`。需要覆盖时填写
   [ROOT Context 示例](../config/tomcat/ROOT.xml.example)中的绝对路径。
2. Tomcat 进程环境中的 `DND_STORAGE_ROOT`。
3. 两处均无配置时使用 Java 的 `${user.home}/.dndtool/campaigns`，即实际 Tomcat
   运行身份的 home。

显式空值、空白、控制字符、相对路径和仓库或应用树内路径均失败关闭。启动结果可从
`/api/host/storage/readiness` 获取。保留所选路径及现有文件，按状态核对配置和权限。

| 启动失败类别 | 核对项 |
| --- | --- |
| `STORAGE_ROOT_INVALID` | 所选路径的语法、绝对本地目录和仓库/应用树边界。两处覆盖均未设置时，检查 JVM 的 `user.home` 是否提供有效的绝对路径 |
| `STORAGE_UNAVAILABLE` | 实际运行身份、权限、可用文件系统、应用资源及 SQLite 原生库加载条件 |
| `STORAGE_ROOT_IN_USE` | 私有根已有独占所有者 |

受管根须在 Git、WAR 和展开应用外。应用分开管理 `runs/`、`saves/`、本机保存标签
`save-metadata/` 和 `rule-library/`，持有整个根的实例锁，运行目录另持独占锁。受管路径及祖先须避开
符号链接和 Windows reparse point。

| 平台 | 私有权限与本地文件系统 | 落盘边界 |
|---|---|---|
| 原生 Windows | 本地 NTFS；根及受管目录/文件归实际 Tomcat 运行账号所有，ACL 只允许该账号，目录向文件和子目录继承 FullControl | 文件 force、SQLite DELETE/EXTRA 和同卷无覆盖硬链接；Java NIO 不提供 Windows 目录同步，本版验证进程中断恢复，不承诺物理断电后的目录项持久性 |
| Linux/WSL | 支持 POSIX owner-only `0700` 目录、文件锁、SQLite 及硬链接的本地文件系统 | 文件 force、SQLite DELETE/EXTRA 与目录 force；仍须独立核验目标存储设备的断电语义 |

新受管目录及显式写入文件按私有权限创建并回读。Windows SQLite 数据库和 journal 从
私有运行目录继承同一 ACL；已有宽泛 ACL 不由应用自动收紧或接管。不支持共享根、UNC、
FAT/exFAT 或可重定向路径。根锁和无覆盖发布条件必须成立。服务换运行账号
属于停机维护，必须保管全部文件并明确重设权限；Windows 管理员的系统接管能力不由应用
ACL 撤销，本版不额外为 SYSTEM/Administrators 添加读取授权。
Windows 部署须先用 `DriveInfo.DriveType` 核对根所在盘为本机固定盘，并核对 `DriveFormat`
为 NTFS。运行时 Java 能拒绝 UNC、非 NTFS 与 reparse 路径，但公开文件系统 API 不能可靠
辨别伪装为盘符的远端 NTFS 映射；盘符本地性是受信任启动配置的前提，不能仅由 `NTFS`
名称推断。隔离候选 Prepare 会在创建目标前检查本地固定盘，不访问网络共享来试探能力。

## SQLite 装配与运行身份

`StorageApplicationListener` 装配 `CampaignStorageService`。SQLite 驱动和受审 JSON
结构声明随 WAR 打包。生产 Tomcat 只需应用运行身份及私有根的访问权限。
Host 直接使用随 WAR 交付的 SQLite JDBC，构建、外部 Tomcat 和本机规则库均无需 MySQL 驱动、凭据或 JNDI 数据源。

监听器在创建存储服务前并行加载存档类型、准备内置标准组合，并用独立的内存连接检查 SQLite。
准备阶段只读取应用声明和随包资源，不扫描战役文件，也不创建工作库。临时连接和加载线程在发布服务前关闭。
驱动注册成功仍可能无法加载原生库。此时就绪检查返回 `503` 和 `STORAGE_UNAVAILABLE`，
应核对运行平台、JVM 原生访问设置及运行账号对驱动临时目录的权限。

标准组合不可用时记录警告。选择该组合仍会得到 `BUNDLED_RULES_UNAVAILABLE`，
已冻结战役的恢复及其他组合仍按各自的校验结果处理。预加载不会授予本机规则包接受资格。

交互启动的 `startup.bat` / `catalina.bat` 从启动进程继承环境，读取
[setenv 示例](../config/tomcat/setenv.bat.example)中的 JVM 设置。Windows 服务的进程环境、
身份和 JVM 选项由服务配置提供。`EnvironmentPropertySource` 用于解析可选 HTTPS
Connector 的环境占位符。普通存储配置直接读取进程环境或外部 Context 参数。

规则库在 `rule-library/originals/` 按原包摘要保管 ZIP，`ledger.db` 记录导入、接受和
操作结果。标准组合由应用随附，自定义组合从准确已接受的原包重组。活动运行及同版恢复
始终核验冻结材料。移动存储根须先停止应用，共同保管原包与账本、残留、数据库/journal、
文件发布和清理材料及全部保存文件。见[备份恢复](backup-and-restore.md)。

## Tomcat 10.1 安全维护

[`pom.xml`](../pom.xml) 中的 `tomcat.version` 只指定[测试容器](testing.md#tomcat-测试依赖)的版本。
外部容器提供 Servlet 6.0 API。[审计 WAR](testing.md#6-war-审计)时确认包内没有嵌入式 Tomcat 或 Servlet API。
更新 Maven 依赖或替换 WAR 都不会给外部 Tomcat 打补丁。

1. 对照 [Apache 安全公告](https://tomcat.apache.org/security-10.html)分别核实测试和运行版本。
   从实际进程、服务或启动参数定位 JDK、`CATALINA_HOME` 和 `CATALINA_BASE`，用安装包内
   `catalina.jar` 的 `ServerInfo.properties` 核实版本。检查 Host、全局和应用 Context
   及部署内容。例如核查 [RewriteValve](https://tomcat.apache.org/tomcat-10.1-doc/rewrite.html)
   时，检查 Host 配置目录和应用 `WEB-INF` 下的 `rewrite.config`。停机时只能核实配置和安装文件。
2. 从 [Apache 下载页](https://tomcat.apache.org/download-10.cgi)选取已修复的 10.1.x 正式版，
   核验 SHA-512 和发布签名。按[同系列迁移指南](https://tomcat.apache.org/migration-10.1.html)
   比较新旧默认配置与实例差异。在新目录保留新版默认值，逐项合入 [Connector](#web-connector)、
   ROOT Context、启动环境和日志设置。仅部署指定 ROOT 应用，逐项确认额外共享库的必要性。
   使用批处理启停时，将停机端口限定在环回地址，按[安全指南](https://tomcat.apache.org/tomcat-10.1-doc/security-howto.html)
   为 `Server.shutdown` 设置独立的高强度随机口令。
3. 单独升级容器时，固定已核验的活动 WAR 摘要和对应的存储合同。按[隔离候选流程](deployment.md#isolated-war-candidate)
   使用独立私有根验证。检查[桌面启动器](deployment.md#windows-dm-launcher)指向的安装目录、JDK、
   候选 WAR 和换包参数。若候选缺失或摘要与活动 WAR 不同，先解决差异，避免启动时意外换包
   或重置存储。应用跨版本升级另行验收。
4. 获授权后按[可回滚替换](deployment.md#4-可回滚替换)停机并备份完整应用、配置和存储根。
   一并保管旧容器、外部证书材料及原启动设置。核对备份、权限和摘要后切换，保持单实例独占根。
   按[启动与验收](deployment.md#5-启动与验收)复核版本、监听、就绪和拒绝路径，再开放使用。
   失败时停止候选，保管现场，恢复旧容器和启动设置，按[回滚流程](deployment.md#6-回滚)
   核对匹配的应用与存储并复验。若切换后有新写入，先独立保管和核对，避免被旧备份覆盖。

## Web Connector

DM 入口固定为 `http://127.0.0.1:8080`。该 Connector 只绑定 `127.0.0.1`；不要为 8080 配置局域网防火墙入站规则，不要启用 AJP、反向代理、`RemoteIpValve` 或 `RemoteIpFilter`，应用也不信任 `X-Forwarded-*`。
SQLite 导入使用 `application/octet-stream`，应用限制完整文件为 16 MiB；Tomcat 的
`maxPostSize` 是表单解析限制，不替代应用的文件字节限制。

### 可选玩家 HTTPS 原型配置

玩家入口可显式设置 `DND_PLAYER_ORIGIN=https://<选定IPv4>:8443` 和
`DND_PLAYER_BIND_ADDRESS=<同一IPv4>`。两项必须准确匹配，缺项、空值、公开/通配地址或
错误端口失败关闭；都未设置时玩家入口关闭。当前仅支持规范私有、链路本地或 loopback
IPv4，loopback 用于隔离验证。配置可通过 ServletContext 参数或进程环境提供，参数优先。
无效配置会关闭玩家请求面并记录有限错误，不会让 DM 入口改绑或自动创建 Connector。

这两项只配置应用请求边界，不创建网络监听。外部 Tomcat 须另外配置独立 HTTPS Connector，
证书 SAN 与所用地址一致，玩家设备须信任颁发者。证书私钥/口令和设备信任材料保留在 WAR/Git
外；没有忽略证书错误或 HTTP 降级入口。DM Connector 仍只绑定 `127.0.0.1:8080`。
玩家 Connector 只接受 `/player`、限定静态资源及 `/api/player/*` 白名单；Host 路由、
错误本地地址/Host、查询串或转发头被拒绝，写请求还必须满足准确 Origin 与 Fetch Metadata。
按[部署指南](deployment.md#可选玩家-https-入口)启用、回退和验收。
