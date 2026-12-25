# Schema 2 角色事实存储


规则角色的检定、装备与健康由 `Schema2CharacterRuntime` 表达类型化命令、适用的原骰、结果、
前后状态与完整历史。`Schema2PreparationIdentity` 是角色初始计划及历史引用的稳定领域事实。
`CampaignDomainEngine` 按战役冻结规则核验历史，SQLite 工作库负责当前运行的控制身份和事务。
[角色基础](schema-2-character-foundations.md) · [数据映射](../design/v2/storage-data-map-and-rollout.md)

初始化版本为 0，后续每个接受事件恰增一次，操作身份唯一；每个 before 必须等于上一 after，
当前状态必须匹配最后 after。规则定义存入冻结材料，装备实例、当前 HP 和真实原骰由业务聚合保存。

## 类型化命令与结果

`Command` 是封闭 union。每类命令仅允许自身字段，不能夹带资源、成长、休息或其他类型输入。
说明字段 `adjudication` 必须已是 NFC、非全空白、1—500 个 Unicode 码点，拒绝 C0/C1
控制字符和孤立 surrogate。完整规则身份、UUIDv4、字段范围和可空值分别验证。

| 事实类型 | 保存内容与形状 |
| --- | --- |
| `CHECK_RESOLVED` 或 `PASSIVE_CHECK_RESOLVED` / `CheckInput` | 完整 `adventure.check` 身份、`ABILITY/SKILL/TOOL`、六属性之一、适用的完整熟练身份、题材 `subject`（`GENERAL` 或 `STONEWORK_ORIGIN`）、DC 0—30、原始优势/劣势布尔裁定及说明；ABILITY 不携带熟练，SKILL 仅 `character.proficiency`，TOOL 仅 `character.tool` |
| `CheckResult` | 依命令保存原骰及选中骰，或被动基础分与有符号调整。两者共用属性修正、基础熟练加值 `baseProficiencyBonus`、实际熟练贡献 `proficiencyBonus`、适用的石工知识来源 `stonecunningRule` 或专精来源 `expertiseRule`、总值、成败及实际优劣势 `effectiveAdvantage/effectiveDisadvantage`。原输入的裁定另行保留。 |
| `ITEM_ACQUIRED` / `EquipmentInput` | UUIDv4 实例、完整 `equipment.item` 身份、`CARRIED` 及说明；实例 UUID 等于本次操作 UUID，历史不能重复取得同一实例身份 |
| `ITEM_EQUIPPED` | 实例、`WORN/MAIN_HAND/OFF_HAND/BOTH_HANDS` 之一及说明；输入不再次指定物品定义 |
| `ITEM_REMOVED`、`ITEM_UNEQUIPPED` | 实例及说明；物品定义与目标位置输入均为空 |
| `HEALTH_EFFECT_RESOLVED` / `HealthInput` | 完整 `adventure.health` 与 `adventure.vital_effect` 身份、可空 `KEEP/REPLACE` 选择及说明；该选择的适用语义需由实际消费者验证 |
| `DEATH_SAVE_RESOLVED` | 完整健康规则及说明；效果身份和临时 HP 选择均为空 |
| `HealthResult` | 有序效果骰列表、可空死亡 d20、可空稳定恢复 d4、非负 `rolledAmount/appliedAmount`；效果骰最多 20 个且每个 1—12，死亡骰 1—20，恢复骰 1—4 |

掷骰检定的 `passiveBaseScore/passiveAdjustment` 均为空，原骰按保存的有效模式验证：优势/劣势皆有或皆无时只有一个 d20，仅有其中之一时两个骰
取高或低；每个 d20 为 1—20。总值等于选中骰加属性/熟练贡献，成败等于 `total >= DC`。
被动检定的 `firstD20/secondD20/selectedD20` 均为空。`passiveBaseScore` 为冻结基础分，`passiveAdjustment` 为按有效优劣势得出的有符号调整（含 0）。总值为两者加属性修正和实际熟练贡献。根事件仅收集真正掷出的骰，选中分支的健康效果独立保留其骰值。

命令种类、实际属性和完整技能身份进入请求摘要。以同一幂等键改变结算方式会产生冲突。重演时先依据冻结检定开关核验组合，再按检定前的角色状态求实际属性修正和基础熟练加值。普通熟练按完整目标身份匹配。石工知识只允许在智力（历史）的石工来历题材使用，实际贡献取当时基础值乘以冻结倍率。题材进入请求摘要。历史读回时，`Schema2CharacterCheckRules` 用当时的初始计划、规则组合和角色状态核验来源与有效模式。掷骰结果与保存的原骰核对，被动结果与冻结参数核对，均重新核验数值与成败。

`contest-check` 以当前世界节点为根事件主体。请求保存焦点、发起方与应对方的角色身份和预期版本、各自选择的属性或技能、优劣势与共同裁定说明。服务器先核验双方资格，再按发起方、应对方的顺序记录原骰。根结果保存双方的选骰、修正、总值、最小获胜分差及裁定（`INITIATOR_WINS`、`RESPONDER_WINS` 或 `UNCHANGED`）。同一事务提交根与幂等回执，读回时依据当时的角色事实、原骰和冻结门槛复算。[对抗检定](schema-2-character-foundations.md#对抗检定)

`group-check` 以当前世界节点为根事件主体。原请求保存焦点、参与者及各自的预期版本、共同的属性或技能与 DC、逐人裁定和两条候选消息。按角色 UUID 文本顺序掷骰，每人的 `CHECK_RESOLVED` 子事件保留其原骰和实际修正。根结果把成员与子操作对应，并记录冻结分数、所需成功人数、实际成功人数、全队成败和选中的消息。严格读回按当时状态、冻结规则与原始骰序验证上述事实。

该 DM 命令通过 `/api/host/storage/domain` 提交。载荷中的 `focus` 沿用世界节点及代次，`rule` 是完整检定身份，`kind` 为 `ABILITY` 或 `SKILL`。两种方式均提交 `abilityKey`、`difficultyClass`（0–30）及 `adjudication`。属性检定的 `proficiency` 为 null，技能检定须提供准确技能身份。`participants` 含 2–16 个互异的 `characterId`，每项携带 `characterVersion`、`advantage` 和 `disadvantage`。两条消息 `successMessage` 和 `failureMessage` 均须出现，各允许 0–4096 个 NFC 码点，拒绝控制字符。版本和 DC 沿用规范十进制字符串。

检定事件不能夹带生命骰结果；只有检定事件保存 `checkResult`。
基础健康效果结果不得携带死亡 d20 或恢复 d4，基础死亡豁免结果不得携带效果骰；
这两类基础事件保存 `healthResult`。下述战斗健康子事件另按准确因果保存结果，
原骰与派生值分别保留，仓储不通过重新执行命令生成缺失结果。

## 完整装备与健康状态

`State.equipment` 最多 32 个 `EquipmentItem(itemId,item,location)`，按 UUID 文本顺序严格排列，
每个实例身份唯一并保留完整物品规则身份。位置仅为
`CARRIED/WORN/MAIN_HAND/OFF_HAND/BOTH_HANDS`；至多一个 WORN，双手占位与任一单手占位冲突。
物品类别、熟练、AC、工具用途及穿脱时间由 `Schema2CharacterEquipmentRules` 结合准确规则镜像判断。

`State.health` 保存临时 HP、死亡豁免成功/失败次数、稳定、死亡及可空稳定恢复分钟和秒。
当前 HP 继续只使用 `State.hitPoints`，不建立第二份权威值。初始健康为
`(0,0,0,false,false,null)`；临时 HP 为 0—65535，成功/失败次数各为 0—2。

- HP 大于 0 时不能死亡或稳定，计数为 0，恢复期限为空。
- 死亡时 HP 为 0、计数为 0、稳定为 false、恢复期限为空。
- 稳定时 HP 为 0、计数为 0、未死亡，恢复期限的分钟／秒必须严格晚于当前时刻，分钟不超过 1,000,000,000。
- 其余零 HP 状态的恢复期限为空；这些形状不授权任何健康状态变化或自动时间收益。

领域历史校验约束每类事件允许改变的字段。检定只能改变角色版本；装备命令保留 HP、健康、成长和
资源，仅允许装备及适用的时间字段变化；健康命令保留装备、时间、成长和资源。
状态结构及邻接检查不替代伤害、治疗、死亡、穿脱或到期恢复的规则语义验证。


## 聚合、投影与直接恢复

`CampaignDomainRepository` 在调用方事务中保存完整角色聚合及关系核验投影。
`CampaignDomainCodec` 的闭合记录登记保护字段形状及类型，一次读回严格核对全历史、参照和投影。
读回失败拒绝继续，不重建遗失的事实。完整文件保留准确冻结材料、完整根子历史和现有业务事实，
打开只恢复和验证既有原骰、装备和状态。

## 历史预算与采用边界

每名规则角色在未封存的战役卷中最多保留 32,768 个类型化子行。[封卷](../storage-vitality-loop.md#scene-archive)后恢复这一卷的全部余量，角色版本、状态、原骰和操作标识延续。初始化保存全部状态。后续版本各计一个状态头，
以及发生替换的职业、生命骰池、资源、装备、熟练、法术等集合条目，再加命令及结果事实。
未变字段沿用前一版，显式空值和空集合仍会覆盖旧值。每个 SQLite 事件行可以承载多条事实。

一次普通检定占 2 行，分别是状态头和检定输入。一次纯战斗时钟占 3 行，含状态头、战斗输入和
健康输入。原格取回占 3 行加更新后的装备条目数。装备改变时替换整个装备列表。
`Schema2CharacterRuntime.checkCandidateCapacity` 对尚无实际骰子的健康候选保守预留最多 20 个效果骰，
已有事件按实际保存的事实计数。角色版本用于连续性和并发核对，单凭版本号不能推算剩余操作次数。
应用在完整命令预检后、首次随机性前检查容量，使用类型化事实即可计算。


真实业务消费者按[共同事务](../design/v2/runtime-and-transactions.md)执行预检、结算、追加、实际读回和历史核验。
只有实际接合的当前模型进入 format 5。验证入口见[领域接合](../design/v2/domain-integration.md#可重复验收索引)。

## 战斗因果事实与精确时钟

角色事件引用准确 combat、根操作、frame、
actor、伤害／暴击及秒推进事实。`COMBAT_DAMAGE_APPLIED`、`COMBAT_DEATH_SAVE_RESOLVED`、
`COMBAT_TIME_ADVANCED` 只由[战斗 owner](schema-2-combat.md)同事务产生，基础请求入口拒绝。
原始攻击骰由战斗保存；角色健康行保存准确健康规则和实际 HP／死亡结果，双向核验因果引用。
同一根可按连续子序号先推进角色时间再结算其死亡豁免，各角色版本连续且不重用子操作键。

[有限施法](schema-2-spells.md)使用 `COMBAT_RESOURCE_SPENT` 与
`COMBAT_HEALING_APPLIED`，分别保存原角色一级位资源消费及 Cure Wounds 治疗的准确结果。
二者引用真实战斗根与施法 frame，资源事件不夹带健康结果；自我治疗先扣资源、再写健康，
两个子事件的角色版本连续。Bless 死亡豁免的一个贡献 d4 随健康结果保存，准确效果来源及
豁免审计由战斗保存并交叉核验；不把它混成基础健康效果或客户端角色命令。

`RestState` 保存分钟、秒余数、上次长休收益分钟／秒和活动休息；`HealthState` 的稳定期限
同样保存分钟／秒。非零秒在成长、检定、装备和休息复制中保留。地面装备仍属于原实例，`GROUND` 必须伴随准确战斗身份和 x/y 格坐标；
其他位置禁止这些字段。战斗伤害导致的掉落与 HP 变化写在同一角色事件中。

`RECOVER_DROPPED_ITEM` 在规则场景历史保存原角色与物品实例的精确引用，并产生一个 `SCENE_DROPPED_ITEM_RECOVERED` 角色子事件。子事件保存原冻结物品身份和携带结果，地面场景及坐标由事件的前态确定。恢复从原根请求和其前缀验证场景、格位、资格、角色版本和实例状态，再核对场景事实与角色子事件。一次取回推进这两段历史的版本，场景安置与时钟沿用取回前的值。

场景及所有者的历史容量按每件待取回装备预留。可能使手持物掉落的行动在掷骰前检查余量。探索移动按终格预留原主人返回掉落格所需的场景事件和每位在场规则角色的六秒时间子事件。个人调查和裁定调查在掷骰前核对提交该次检定后仍有这份余量。改变场景名册时按新名册核对倒地者起身、待取回装备、归位时间和未完成怪物休息所需的余量。实际完成一项后，只为剩余事项留出容量。离场和关闭场景仍各有独立的场景额度。

完整战役恢复同时核对场景及其角色历史，拒绝缺少根归属的角色事件。
