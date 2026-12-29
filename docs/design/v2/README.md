# v2 设计导航

这里记录产品设计与实现选择。“v2”是这组设计的名称，战役文件、规则包和规则发布各有自己的版本。查具体问题时可以从以下入口开始。

| 想了解什么 | 从哪里开始 |
|---|---|
| DM 或玩家现在可以做什么 | [产品说明](../../product.md) · [工作台操作](../../storage-vitality-loop.md) · [规则覆盖表](../../rules/srd-5.1-coverage.md) |
| 一项功能由哪些代码和测试负责 | [领域索引](domain-integration.md) · [当前实现与后续设计](adoption-boundaries.md) · [测试指南](../../testing.md) |
| 调整家规数值还是增加一种行为 | [模组分层](module-layering.md#数据扩展与行为扩展) · [机制接入指南](mechanism-integration-checklist.md) |
| 设计能否表达一条复杂规则 | [16 个规则行为示例](rule-behavior-interface-validation.md) · [本地 SRD 索引](../../references/srd-5.1/README.md) |
| 设计假设发生了变化 | 在对应专题说明需求、取舍和受影响的调用方。实现随之改变时，一起更新代码、测试和相关使用说明。 |

## 当前运行方式

DM 一次主持一个活动战役。新建或打开文件时，应用为它建立独占的 SQLite 工作库。每个命令在一次事务中写入状态、原骰、历史、版本和请求收据。玩家使用默认关闭的独立 HTTPS 入口。多个场景可以保有各自的位置、时钟和待决动作，由 DM 选择当前推进的场景。

| 材料 | 用途 |
|---|---|
| 标准规则与自定义组合 | 标准战役使用 WAR 随附的四个原包。自定义战役按顺序选择一至八个本机已接受的原包。候选、结算、来源展示和历史校验都使用战役冻结的材料。 |
| 战役包 JSON，格式 2 | 提供[开场布置](../../campaign-packs.md)。每次加载都用标准规则建立新战役。 |
| 战役文件 `RULE_BOUND_CAMPAIGN`，格式 5 | 保存冻结规则、历史卷、未封存根和结果摘要。打开时核对应用模型和规则组合，按[操作与校验流程](../../campaign-operation-flows.md)恢复当前状态和待决选择，建立新运行。故障后恢复原库则沿用原运行和收据，核验后更新安全代次。 |
| 完整 SRD 规则族 `dnd5e2014_srd51_se` | release 1 处于 DRAFT，canonical/archive 目标为 2/2。整套规则按[跨领域发布条件](../../rules/srd-5.1-complete.md#6-完成判定)验收。 |

## 如何阅读

### 规则内容与执行

- [模组分层](module-layering.md)说明核心、应用机制、模组和界面的职责。[模组接口](module-interface-baseline.md)定义身份、依赖、字段操作与来源链。[组合示例](schema-2-composition-validation.md)展示三个包的覆盖过程。
- [制品](../../rules/schema-2-rule-artifacts.md)、[导入与接受](../../rules/schema-2-installation-and-acceptance.md)和[本机规则库](local-rule-library.md)说明原包怎样进入战役。[规则存储与版本](rule-storage-and-versioning.md)说明运行、文件打开和本机恢复分别读取什么。
- [角色状态与历史](character-state-and-history.md)讨论角色身份、形态、召唤和群组回合。[玩家参与](player-participation.md)说明成员、控制权、共享、裁定及重新连接。

### 行动、时间和空间

- [动作继续](action-continuation-protocol.md)和[持续效果](ongoing-effect-protocol.md)处理反应、暂停、触发、压制与结束。[多目标伤害](multi-target-save-damage.md)和[施法扩展](spellcasting-extension-contract.md)讨论共享骰点、逐目标结算及施法授权。
- [世界与场景](world-and-scene-spaces.md)区分现有二维网格和后续跨空间影响。[空间与区域](spatial-and-area-contract.md)讨论三维体积、视线、联动移动及安置。
- [时间与日历](time-and-calendar.md)讨论自然日、黎明和个人期限。[物件与魔法物品](objects-and-magic-items.md)讨论同调、充能和符文触发。

### 存储与故障恢复

- [架构](../../architecture.md)、[结构声明与计划](storage-schema-and-planning.md)及[数据映射](storage-data-map-and-rollout.md)说明数据归属、表结构、初始化和校验。
- [运行与事务](runtime-and-transactions.md)说明接收命令、锁与提交结果查证。[保存与恢复](save-and-recovery.md)说明初始、手动和最终保存的发布流程、分卷与重演、结束与清理。[玩家步骤与自动保存](player-steps-and-auto-save.md)讨论后续的计步与周期保存。
- [SQLite 交付与旧资料保管](mysql-retirement.md)说明现有应用的构建和测试范围。原 MySQL 资料的保管与恢复见[数据库](../../database.md)和[备份与恢复](../../backup-and-restore.md)。
