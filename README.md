# Local 5E Campaign Tool

Local 5E Campaign Tool 帮助一名 DM 在本机主持 D&D 5e 2014 战役。DM 可以独自管理整桌，也可以邀请玩家在各自的设备上查看角色卡、提议行动和处理反应。战役保存在本机，玩家 HTTPS 入口默认关闭。

[安装与启动](docs/getting-started.md) · [主持第一场战斗](docs/dm-workbench-playtest.md) · [当前规则范围](docs/product.md#当前可用范围) · [开发与验证](#构建与测试)

## 从一场冒险开始

部署后打开 `http://127.0.0.1:8080`，进入主持工作台。可以从三种方式开始。

| 想做什么 | 如何开始 |
|---|---|
| 用现成的队伍熟悉战斗 | 点击“开始狼舍战役”。四名角色和一只守洞狼已经就位。按[试跑指南](docs/dm-workbench-playtest.md#角色的普通攻击)选择攻击者、目标和手中武器，查看骰点、伤害及剩余 HP。 |
| 主持连续冒险 | 在工作台加载本机[战役包](docs/campaign-packs.md)，如仓库中的[林道与旧天文台](docs/examples/journey.json)。按[连续试跑](docs/dm-workbench-playtest.md#用公开样例试跑连续冒险)带队调查、战斗、旅行和回访。单场遭遇可用[林道伏击主持单](docs/ambush.md)。 |
| 自己建队 | 输入战役名称，使用标准规则创建。建好角色后安排位置、设置场景，再进入探索或战斗。参见[短冒险流程](docs/storage-vitality-loop.md#跑一段短冒险)。 |

工作台左栏管理规则库和玩家，右栏显示角色卡和局部地图。开战前可在“设置开场”中分组、调整隐匿和先攻顺序。点击地图填入移动目标，提交后在命令输出中查看结果。战役记录保留早先的行动和便笺。[工作台操作](docs/storage-vitality-loop.md#战役工作台)

## 当前已实现

### 角色与成长

标准规则可用标准数组创建人类、矮人和山丘矮人的 PC 或 NPC。矮人穿重甲时保有 25 尺步速，可使用[石工知识](docs/rules/schema-2-character-foundations.md#石工知识)。山丘矮人每个角色等级还会从[强韧](docs/rules/schema-2-character-statistics.md#山丘矮人强韧)获得额外最大 HP。

| 职业 | 支持的职业等级 | 玩法举例 |
|---|---|---|
| 战士 | 1–6 | [防御风格与动作如潮](docs/rules/schema-2-fighter-actions.md)、[回气](docs/rules/schema-2-second-wind.md)、勇士的[精通重击](docs/rules/schema-2-improved-critical.md)、五级的[额外攻击](docs/rules/schema-2-extra-attack.md) |
| 游荡者 | 1–2 | 一级选择四项职业技能与两项专精，符合条件的命中可以追加[偷袭](docs/rules/schema-2-rogue.md)。二级可用附赠动作疾走、撤离或躲藏。 |
| 生命领域牧师 | 1–2 | 祝福术、疗伤术和圣火术。二级可用[引导神力](docs/rules/schema-2-channel-divinity.md)分配治疗或驱散亡灵。 |
| 法师 | 1–5 | 法术书、准备法术、[奥术回想](docs/rules/schema-2-arcane-recovery.md)、护盾术和法术反制。塑能学派法师用一环燃烧之手时可[保护锥形内的同伴](docs/rules/schema-2-spell-save-damage.md#法术塑形)。 |

[产品说明](docs/product.md)列出各等级实际开放的特性、[职业戏法](docs/rules/schema-2-cantrips.md)和多职业限制。需要自行裁定的角色可用自由卡，直接记录属性、职业、熟练和生命值，在同一张地图上参与 DM 裁定的遭遇。

### 探索与战斗

- 检定可以预设成败后果。反复搜寻可用[被动检定](docs/rules/schema-2-character-foundations.md#被动检定)，争抢物品可用[对抗检定](docs/rules/schema-2-character-foundations.md#对抗检定)，结伴过沼泽可用[团队属性检定](docs/rules/schema-2-character-foundations.md#团队属性检定)。
- 世界节点之间可旅行。局部场景使用五尺网格。DM 选择当前推进的场景，其他场景的时间和待处理动作暂停。回访时可以从原来的位置和进度继续。
- [遭遇开场](docs/rules/schema-2-combat.md#encounter-opening)逐人判断受惊。战斗支持[移动与反应](docs/rules/schema-2-combat.md)、[短弓和箭支](docs/rules/schema-2-ranged-attacks.md)、[擒抱与推撞](docs/rules/schema-2-melee-control.md)、[卧倒、爬行与起身](docs/rules/schema-2-prone.md)。狼和地狱犬可在自己回合或借机时[啮咬](docs/rules/schema-2-monster-attacks.md)，地狱犬还能[吐息和充能](docs/rules/schema-2-monster-breath.md)。
- 合格的近战命中可选择击昏。角色能从指定出口撤出，停战后按原位置、生命值与装备继续探索。[战斗交接](docs/rules/schema-2-combat.md#combat-handoff)

### 规则、保存与继续

标准规则使用应用随附的四个规则包。需要家规时，在“自定义规则组合”中审阅、接受并按顺序选择最多八个包。应用检查依赖和支持范围。例如[检定变体](rule-packages/srd51-runtime/dm-runtime-check-variant/package-guide.md)把运动的默认属性改为感知，也允许 DM 为长距离游泳选择体质（运动）。战役开始后固定使用选定的组合。[标准包指南](rule-packages/srd51-runtime/package-guide.md)

每条成功的命令都写入本机 SQLite。手动保存可以保留待决反应、已付资源和骰点，正常结束会生成最后一份完整文件。重新打开文件可从保存点继续。遇到意外中断时，先在工作台处理未结束的运行。[保存与恢复](docs/storage-vitality-loop.md#保存导入删除与残留)

工作台只读写当前应用模型的 `RULE_BOUND_CAMPAIGN` 格式 5 文件，每份文件包含全部历史卷、未封存的操作和冻结规则。
导入时会拒绝其他格式。工作库残留只能用匹配的应用版本恢复。
[操作与校验流程](./docs/campaign-operation-flows.md)列出检定、场景动作、保存和恢复的检查时点。

移机时保留同版应用和完整文件，自定义组合还要在目标机器上导入并接受匹配的原包。默认存储目录是运行账号的 `${user.home}/.dndtool/campaigns`，可用 `DND_STORAGE_ROOT` 指定其他私有目录。[备份清单](docs/backup-and-restore.md)

## 产品目标

项目以 D&D 5e 2014 的 SRD 5.1 为规则范围，目标覆盖角色构筑、冒险、战斗、装备、法术、怪物和魔法物品。服务端计算有明确规则的结果，DM 对需要叙事判断的部分作出裁定。

[机制覆盖表](docs/rules/srd-5.1-coverage.md)列出已实现的玩法和缺口。[完整 SRD 规则族](docs/rules/srd-5.1-complete.md)处于 DRAFT，按跨领域条件发布。开发者可从 [v2 设计导航](docs/design/v2/README.md)查找专题，用[机制接入指南](docs/design/v2/mechanism-integration-checklist.md)选择验证范围。

## 产品边界

DM 入口只绑定本机环回地址。可选的玩家 HTTPS 入口需要单独配置。DM 逐人批准加入，分配角色控制权和共享范围。玩家只能查看获准的内容，从服务端给出的行动中选择。怪物的当前或最后已知位置按各角色的观察结果显示。[躲藏、观察与掩护](docs/rules/schema-2-observation.md)

**共享行动记录会一并共享此前写入的战役便笺。** 开启共享前请核对便笺和成员，主持秘密另行保管。

主持接口和完整战役文件只对 DM 开放。项目不提供公网服务、匿名旁观、全局玩家账号、多 DM、聊天或投票。规则包声明内容，应用负责执行和数据库结构。脚本插件、用户提供的 SQL、公开 API 和推送均在当前范围之外。

[配置玩家入口](docs/deployment.md#可选玩家-https-入口) · [安全说明](docs/security.md) · [四人战斗与恢复验证](docs/testing.md#four-player-combat) · [架构](docs/architecture.md)

## 技术栈

| 层级 | 技术 |
|---|---|
| 运行时 | Java 21 |
| Web 容器 | Apache Tomcat 10.1，外部 WAR 部署 |
| Web API/UI | Jakarta Servlet 6.0、HTML、原生 JavaScript |
| 数据库 | 进程私有 SQLite，随 WAR 交付 JDBC 驱动 |
| JSON | Gson 2.14 |
| 构建 | Maven 3.9 |
| 测试 | JUnit 5、真实临时 SQLite、独立规则向量与成品场景 |

## 架构概览

```text
本机浏览器
  └─ http://127.0.0.1:8080/host/storage
       └─ Servlet / HTML / JavaScript
            └─ Service：验证、事务、幂等与规则边界
                 └─ JDBC Repository
                      └─ 私有 SQLite 战役工作库
```

应用按职责分为 `web`、`security`、`service`、`persistence` 和 `module` 包。Servlet
不直接执行 SQL，Repository 不决定业务权限，浏览器展示服务端状态；跨表业务操作由 Service
拥有事务边界。

## 环境要求

- JDK 21；
- 从源码构建时需要 Maven 3.9 或兼容版本；
- Apache Tomcat 10.1；
- SQLite 存储使用原生 Windows 本地 NTFS/私有 ACL，或 Linux/WSL 的 POSIX 私有文件系统；文件锁、硬链接及平台落盘边界见[配置](./docs/configuration.md#sqlite-当前应用存储配置)；
- 支持现代 JavaScript 的本机浏览器。

使用狼舍战役和当前 DM 工作台时，请从对应版本的源码构建 WAR。安装和首次启动见[快速开始](./docs/getting-started.md)。

## 构建与测试

从源码生成应用 WAR 可在仓库根目录运行 `mvn -DskipTests package`，产物为
`target/dnd-tool-se-0.20.0.war`。这条命令只打包。改动应用机制、API 或存储时，按变更选择
JUnit 用例，例如启动逻辑用 `mvn '-Dtest=StorageApplicationListenerTest' test`。

可运行规则模组用已有应用 WAR 运行作者场景。以下命令核对该 WAR 随附标准组合的巨剑攻击、伤害及目标剩余 HP。

```sh
python3 -B tools/rule-packages/verify-module-scenario.py --war target/dnd-tool-se-0.20.0.war \
  --case weapon-damage rule-packages/srd51-runtime/scenarios/standard.json
```

开发中的模组可单独构建候选 ZIP 并传给同一入口，见[模组场景指南](./rule-packages/srd51-runtime/scenarios/README.md)。SQLite 测试、无 MySQL 环境验收和 WAR 审计见[测试指南](./docs/testing.md)。

离线 DRAFT 语言与工具目录使用 `python3 -B tools/rule-packages/catalog-vector.py --check rule-packages/srd51-complete` 核对正式作者内容。应用读取器与安装测试另用固定夹具。见[独立作者验证](./docs/rules/language-author-package.md#独立验证)。

## 数据库与部署

在外部 Tomcat 中将发行 WAR 部署为 `ROOT.war`。WAR 自带 SQLite JDBC，启动无需配置 JNDI 或 MySQL。
私有存储根、可回滚替换与验收见[部署指南](./docs/deployment.md)。
在 Windows 上，DM 可用[桌面启动器](./docs/deployment.md#windows-dm-launcher)部署当前构建的 WAR 并打开工作台。实机验收可给快捷方式指定换包时清空的战役根。启用后，每次 WAR 内容改变都会先完整备份，再启用空白根。重复启动相同 WAR 会保留进度。

当前应用、默认构建与测试只需要 SQLite。本机规则库保管已接受原包，历史 MySQL 库、账号、迁移账本和工具按匹配版本单独保管。[数据库合同](./docs/database.md#迁移合同) · [候选验收](./docs/testing.md#mysql-free-acceptance)

## 安全与数据约束

- Host 入口只接受精确的 `http://127.0.0.1:8080` origin，不信任 `X-Forwarded-*`；
- 可选玩家入口要求准确配置的 HTTPS 地址、端口和 origin，只开放玩家页面、资产及有限 API；
- 主机写请求通过 `X-CSRF-Token` 请求头提交会话令牌，并校验 Origin/Referer、Fetch Metadata、状态 epoch、对象版本和幂等键。
- 客户端不能指定骰点、选中骰、派生修正、最终结果、效果算法或规范业务身份；
- 未知、重复、未发布、摘要不一致或不受支持的冻结规则必须失败关闭；
- 权威状态、事件、骰子、效果、字段变化、版本和幂等结果在同一事务提交或回滚；
- SQLite 完整 JSON 保留战役状态、历史与规则材料，排除玩家凭据、私钥和本机控制材料。

## 项目结构

```text
src/main/java/com/dndtool/
  module/          不可变规则模型、内置目录、规范编码与哈希校验
  persistence/     SQLite 结构、规则账本、战役事实仓储与 Host 状态代次接口
  security/        loopback 主机边界和请求安全过滤器
  service/         业务验证、诊断编排、事务、幂等和存档服务
  web/             SQLite 启动与就绪检查、Servlet、HTTP DTO 与页面支持
src/main/resources/storage/
                    战役结构声明与内置规则原包
src/main/webapp/    WAR 的 Host / Player HTML、web.xml、JavaScript 和 CSS
src/test/           单元、边界、结构和集成测试
docs/               架构、规则、配置、安全、测试和运维指南
config/tomcat/      不含秘密的外部 Tomcat 配置示例
tools/              规则制品与摘要校验、SQLite 隔离启动和验收工具
```

## 文档索引

[英文 SRD 5.1 语义说明](docs/semantics/srd-5.1/README.md)整理原文规则和项目解释。具体玩法的实现与限制见[应用覆盖表](docs/rules/srd-5.1-coverage.md)。

| 文档 | 内容 |
|---|---|
| [快速开始](./docs/getting-started.md) | 环境前提、构建、配置和最小启动验收 |
| [产品说明](./docs/product.md) | 当前行为、v2 使用流程与暂缓范围 |
| [战役工作台](docs/storage-vitality-loop.md) | 规则选择、行动、选档与恢复 |
| [领域索引](docs/design/v2/domain-integration.md) | 各项功能的代码、数据与测试入口 |
| [v2 设计导航](docs/design/v2/README.md) | 当前实现、设计目标和相关专题 |
| [模组分层](docs/design/v2/module-layering.md) | 应用、规则内容和界面如何协作 |
| [规则行为示例](docs/design/v2/rule-behavior-interface-validation.md) | 16 个 SRD 示例的设计推演和程序支持范围 |
| [本机规则库](./docs/design/v2/local-rule-library.md) | 准确原包、独立接受、组合准备及移机打开 |
| [世界与场景焦点](./docs/design/v2/world-and-scene-spaces.md) | 当前节点与二维网格、单焦点和全状态恢复，及跨空间被动因果目标 |
| [时间与日历](./docs/design/v2/time-and-calendar.md) | 目标空间钟、自然日和黎明、个人经历与期限迁移 |
| [空间与区域](./docs/design/v2/spatial-and-area-contract.md) | 目标三维体积、范围证明、联动移动和生成/返回安置 |
| [物件与魔法物品](./docs/design/v2/objects-and-magic-items.md) | 目标物件身份、同调、魔杖充能、符文条件与直接恢复 |
| [局域网玩家参与](./docs/design/v2/player-participation.md) | 玩家参与设计与原型采用边界 |
| [JSON 结构声明与战役建库](./docs/design/v2/storage-schema-and-planning.md) | 有限声明格式、依赖闭包、确定性计划、示例、初始化与结构恢复 |
| [存储数据覆盖与替换路线](./docs/design/v2/storage-data-map-and-rollout.md) | 当前表组/领域/所有者映射、公共接口、配置切换、实施步骤与验收 |
| [Agent 项目上下文](./docs/agent-context.md) | 新会话使用的精简项目地图和权威资料索引 |
| [架构](./docs/architecture.md) | 产品范围、组件、事务与信任边界 |
| [规则与战役存储](docs/rule-database-separation.md) | 随附包、本机规则库和战役工作库的分工 |
| [规则包导入与接受](docs/rules/schema-2-installation-and-acceptance.md) | 原始 ZIP、摘要、审阅、接受和结果查证 |
| [schema 2 来源到运行快照](./docs/rules/schema-2-runtime-snapshot.md) | 历史来源与运行快照保管、当前冻结组合与直接恢复入口 |
| [schema 2 初始语言／工具授予](./docs/rules/schema-2-proficiency-grants.md) | 真实来源与稳定槽、原子授予字段、跨模组选择和固定快照计划 |
| [schema 2 检定、装备与健康作者来源](./docs/rules/schema-2-foundation-authoring.md) | 四类类型化定义、字段和引用、负修正、清空、纯组合与真实来源边界 |
| [schema 2 角色事实存储](./docs/rules/schema-2-character-fact-storage.md) | 准确镜像、检定/装备/健康输入与结果、前后状态、历史预算及仓储直接恢复 |
| [schema 2 检定、装备与健康基础](./docs/rules/schema-2-character-foundations.md) | 真实检定、装备实例、健康变化、命令幂等、完整局部历史与直接恢复 |
| [schema 2 战斗作者来源](./docs/rules/schema-2-combat-authoring.md) | 战斗算法、近战与远程武器及步行的类型化来源 |
| [schema 2 内部战斗与动作继续](./docs/rules/schema-2-combat.md) | 真实攻击/移动/机会攻击、回合、倒地/掉落、共享秒时钟、完整历史与恢复 |
| [schema 2 施法作者来源](./docs/rules/schema-2-spell-authoring.md) | 生命领域与法师来源、学习名单、固定抗魔环境 |
| [schema 2 有限施法与持续效果](./docs/rules/schema-2-spells.md) | 真实成本/法术书、Shield/Counterspell/Ready、独立压制、专注/到期及探索转移 |
| [schema 2 有限怪物与火焰吐息](./docs/rules/schema-2-monster-breath.md) | 类型化怪物/动作、完整点格目标、共享伤害/豁免、充能、专注共同切面与局部恢复 |
| [共同业务写入与初始化准备](./docs/rules/business-write-transactions.md) | SQLite 共同事务与历史运行守卫的保管 |
| [SRD 5.1 本地原文索引](./docs/references/srd-5.1/README.md) | 按主题定位 403 页检索文本，核对本地 PDF 与官方出处 |
| [完整规则目标](./docs/rules/srd-5.1-complete.md) | SRD 5.1 功能覆盖、自动化边界和兼容要求 |
| [冻结 v1 规则规范](./docs/rules/srd-5.1.md) | 现有稳定键、算法、范围、规范化和模组关系 |
| [职业特性 v2](./docs/rules/class-features-v2.md) | 12 职业/子职业特性矩阵、资源恢复与阻断边界 |
| [多职业共享法术位 v2](./docs/rules/multiclass-spell-slots-v2.md) | DRAFT 施法贡献与共享位采用范围 |
| [Archive format 2 角色投影](./docs/rules/archive-format-2-character-state.md) | 历史 DRAFT 片段的保管和当前格式接受边界 |
| [配置](./docs/configuration.md) | SQLite 存储根、Tomcat 运行身份与可选玩家 HTTPS Connector |
| [数据库](./docs/database.md) | SQLite 工作库与原 MySQL 数据保管 |
| [安全](./docs/security.md) | 请求边界、权威输入、最小权限与秘密处理 |
| [测试](./docs/testing.md) | 应用定向测试、独立模组场景、集成测试和 WAR 审计 |
| [公开仓库发布检查清单](./docs/public-release-checklist.md) | 私有迁移仓库公开前的内容审计与 GitHub 设置确认 |
| [部署](./docs/deployment.md) | 可回滚的 Tomcat 根上下文部署与验收 |
| [备份与恢复](./docs/backup-and-restore.md) | 应用存档和数据库级恢复边界 |
| [故障排查](./docs/troubleshooting.md) | 启动、数据库、请求和测试常见故障 |

## 许可证

本项目的原创软件代码采用 [Apache License 2.0](./LICENSE) 授权。内置规则文档和种子数据中
源自 SRD 5.1 的部分采用 [Creative Commons Attribution 4.0 International](https://creativecommons.org/licenses/by/4.0/)
授权。适用范围、法定署名和修改说明见 [NOTICE](./NOTICE)。

## 参与开发

从[贡献指南](CONTRIBUTING.md)选择适合改动的验证方式。自动化贡献者另见[仓库说明](AGENTS.md)和[项目地图](docs/agent-context.md)。
