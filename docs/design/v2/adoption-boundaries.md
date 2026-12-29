# v2 设计与当前实现

要查某项玩法能否在工作台使用，从[领域索引](domain-integration.md#sqlite-retained-capabilities)找命令、数据和测试。要扩展玩法，先确定它改变了哪条现有路径，再按[机制接入指南](mechanism-integration-checklist.md)选择相关检查。这里集中说明跨领域的设计取舍。

## 当前运行选择

| 场景 | 当前行为 | 扩展时关注什么 |
|---|---|---|
| 开团和选择规则 | SQLite 是 Web 应用的唯一运行库。标准战役从 WAR 读取四个原包。自定义组合从[本机规则库](local-rule-library.md)选择已接受的有序成员。 | `CampaignRuleSupport` 核对组合与建卡模板，`CampaignRuleContext` 向创建、候选、结算和历史校验提供同一套冻结规则。新增内容可复用已有机制。 |
| 初始化与恢复 | 应用从 [JSON 声明](storage-schema-and-planning.md)建立私有工作库。新运行首次完整保存成功后开放写入。恢复原库时核验原结构、种子、状态和收据。 | 新增状态时覆盖初始值、当前值、历史和待决选择。复杂状态采用类型明确的聚合，关系投影独立核验。投影损坏时拒绝读取。 |
| 执行命令 | 根目录独占锁与服务内串行执行保证单写。一次 `BEGIN IMMEDIATE` 事务提交对象变化、原骰、根事件与子事件、版本和请求收据。 | 全部目标、两个结果分支、版本和容量均在取骰前校验。提交或回滚结果未知时暂停写入，核验原库后更新安全代次。见[运行与事务](runtime-and-transactions.md)。 |
| 保存和继续 | `RULE_BOUND_CAMPAIGN` format 5 保存规则解释、成员、条目、来源链及战役状态。初始、手动和最终保存共用[文件发布流程](save-and-recovery.md)。 | 打开文件时核对规则并建立新运行。保留 `Schema2PreparationIdentity` 等业务引用，重新建立物理运行身份、会话代次和本机收据。结束时保留所有未决动作。 |
| 世界与场景 | 每个主体有唯一位置。DM 切换焦点并裁定旅行耗时。各场景时钟、角色经历和未决动作随文件保存，后台暂停。 | 当前按二维网格执行。新增跨空间影响时，明确距离依据、涉及对象、可继续的选择和共同提交范围。见[空间与焦点](world-and-scene-spaces.md)。 |
| 玩家参与 | DM 逐人审批、分配控制及共享范围。玩家使用独立 HTTPS 会话和服务端候选。 | 检查撤权、重连、逐人可见性与原请求查证。设备信任和实际网络连接按[部署指南](../../deployment.md#可选玩家-https-入口)单独验证。 |

## 容易混淆的玩法

| 问题 | 适用范围与验证入口 |
|---|---|
| 规则卡和自由卡怎样分工？ | 规则卡按组合结算。自由卡由 DM 维护字段、等级与熟练，可执行固定修正检定和豁免。两类卡共享网格与裁定场景，分别校验检定分支。见 `CampaignManualIntegrationTest`、`CampaignCheckEffectsTest` 和 `CampaignScenePlacementIntegrationTest`。 |
| 职业能升到几级？ | 标准规则支持战士 1–6 级、[游荡者](../../rules/schema-2-rogue.md) 1–2 级、[生命领域牧师](../../rules/schema-2-channel-divinity.md) 1–2 级、法师 1–5 级。具体授予和多职业限制见[产品说明](../../product.md#职业与成长)。 |
| 被动检定和观察怎样关联？ | DM 可以直接发起[被动检定](../../rules/schema-2-character-foundations.md#被动检定)。[躲藏与搜索](../../rules/schema-2-observation.md)按观察者分别计算察觉和可见性。两者分别由 `CampaignPassiveCheckIntegrationTest` 和 `Schema2ObservationRulesTest` 验证。 |
| 哪些对抗会改变战斗状态？ | [节点对抗](../../rules/schema-2-character-foundations.md#对抗检定)比较两人的检定结果。[擒抱和推撞](../../rules/schema-2-melee-control.md)会占用攻击次数，校验目标资格并改变约束、姿态或位置。拖带还需处理移动成本和借机反应。 |
| 倒地后何时能移动？ | [倒地规则](../../rules/schema-2-prone.md)覆盖主动卧倒、爬行、起身和受击。战斗按移动预算结算，探索移动和起身各推进六秒。怪物主动姿态、多格体型和一般搬运另有设计需求。 |
| 谁能推进时间？ | 当前焦点内的时间命令协调当地角色的经历与休息。后台角色保持原进度。长休间隔按本人经历判断。[多人休息](../../rules/schema-2-character-rest.md#焦点空间与个人经历时间) · [空间测试](domain-integration.md#可重复验收索引) |

技能与属性的搭配、团队检定、石工知识、山丘矮人强韧、重甲步速和战士各项特性的实现与限制见[机制覆盖表](../../rules/srd-5.1-coverage.md)。新角色加入等级、完整构筑编辑器、更多职业特性和玩家操作按各自用例扩展。

<a id="phase-four-adoption"></a>

## 后续设计怎样落到实现

[规则行为示例](rule-behavior-interface-validation.md)给出了 16 个场景的输入和预期结果。可以选其中一个行为作为起点。例如，检验擒抱可以使用当前单格角色，涉及大型生物的情形还需要占格和触及规则。下表列出各类扩展需要解决的具体问题。

| 主题 | 设计与验证重点 |
|---|---|
| [动作与反应](action-continuation-protocol.md)、[共享伤害](multi-target-save-damage.md) | 哪一步扣除攻击次数或反应，何时公开骰点，如何对完整目标集逐人结算减免、失能和专注。 |
| [三维区域](spatial-and-area-contract.md)、[跨空间影响](world-and-scene-spaces.md#causal-scope) | 如何确定视线、范围和落点，如何同时提交前后台生命值变化并保留原动作进度。 |
| [持续效果](ongoing-effect-protocol.md)、[形态与召唤](character-state-and-history.md) | 哪个事件触发或结束效果，如何恢复压制原因、形态生命值、群组回合或疾病进程。 |
| [日历](time-and-calendar.md)、[物件](objects-and-magic-items.md)、[施法](spellcasting-extension-contract.md) | 如何识别同一次黎明、物件和授权，怎样处理转移、充能与符文触发。开放式神祇援助和任意符文条件仍需具体裁定规则。 |
| [玩家参与](player-participation.md#当前原型与剩余采用)、[自动保存](player-steps-and-auto-save.md) | 玩家直接操作自由卡、更多动作与裁定流程分别扩展。周期生成保存文件前需测量容量、增长和保留成本。现有命令在提交时持久化。 |

新增或替换机制时，沿受影响的命令核对校验、结果、历史及恢复。检查过期请求、重复执行、部分写入风险和暂停点续作。涉及文件系统时，分别验证目标平台的权限、锁、发布、低磁盘空间及中断恢复。具体方法见[测试指南](../../testing.md)。

完整规则族按[跨领域条件](../../rules/srd-5.1-complete.md#6-完成判定)发布。旧 MySQL 资料按[对应版本](../../database.md)保管。实际数据迁移、重建或部署需要对具体目标的授权。
