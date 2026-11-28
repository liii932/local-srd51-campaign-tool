# Schema 2 法术来源的范围豁免伤害

## 采用范围与准确资格

`SRD_2014_BURNING_HANDS_V1` 是独立于
`SRD_2014_BURNING_HANDS_METADATA_V1` 的真实消费者。两种作者算法均保留；旧元数据包不会
自动取得执行资格。新算法的固定来源页为本地 SRD [p.123](../references/srd-5.1/pages/page-123.md)，
作者/准确来源及镜像沿用[施法作者合同](schema-2-spell-authoring.md)，真实获得与准备沿用
[有限施法合同](schema-2-spells.md)。它仅采用本文列出的有限分支，不代表完整范围法术或完整 SRD 覆盖。

施法者须实际取得单职业 Wizard 1—5 级 profile，真实法术书已学且已准备本准确法术，并已
完成当前等级的学习。profile 的能力必须为 Intelligence；DC 保存真实 INT 调整值和 PB，
结果为 `8 + INT 调整值 + PB`。实际施放消费一次 action 和所选真实 `character.resource`
法术位。只接纳当前等级已取得的一至三环位：分别为 3d6、4d6、5d6；其他位阶明确拒绝。
不能从元数据名单、客户端 DC、等级或骰式取得资格。

燃烧之手在正常发声、双手空闲、无需材料的活动战斗中施放。其他有姿势成分的法术仍按各自的手位要求施放。

当前不接纳探索施放或 Ready 持有此范围法术；Ready 在准备及付款前返回
`S2_SPELL_READY_AREA_UNSUPPORTED`。其他角色在法术效果全部完成后响应
`CAST_COMPLETED` 的 Ready 沿既有唯一动作流执行。

## 法术塑形

选择塑能学派并实际取得 Sculpt Spells 的法师，可在声明一环燃烧之手时选零、一或两名保护对象。每个对象都必须是声明时处于十五尺锥形内、施法者看得见的其他生物，角色和规则怪物均可，阵营不限。主持端按施法者视野提供选择，玩家端还受该会话的共享权限限制。方向和保护选择随宣告固定。服务器在支付动作、法术位或掷骰前拒绝不合格的整次选择。[SRD 第 54 页](../references/srd-5.1/pages/page-054.md)

主持人可在施法表单选一环、法术和方向，并勾选保护对象。玩家在战斗动作中选择方向，有可保护对象时可以勾选、取消勾选，再点“宣告施法”。点“取消施法”会丢弃这次选择，保留动作和术位。玩家结果仅显示结算时和查看时均获准看见的生物。

施法完成时，服务器按场上的实际位置重新确定整批目标。被选择且仍受法术影响的生物自动通过敏捷豁免，伤害为零，其裁定中保留目标身份与零伤记录。其余生物照常豁免，包含玩家无权看到的生物。二、三环施放沿用原有共享伤害，不提供保护选项。

## 完整目标、对象与反应边界

`CastInput` 使用空的 creature target 列表和唯一 `coneDirection`（0—7）表达方向。
保护选择另存于 `sculptedTargets`。方向编号从 0 到 7，依次为东、东南、南、西南、西、西北、北、东北。范围使用
[有限怪物合同](schema-2-monster-breath.md)相同的正常可见平面方格、Small/Medium 点格与
`S2_POINT_CONE_CHEBYSHEV_V1` 完整空间政策。十五尺锥形排除原点，完整枚举已登记的角色
及怪物、位置、纳入原因和确定顺序；敌友、免疫和零 HP 均不允许删去 candidate。
方向在声明时固定，位置和实际目标在真实法术完成、开始共享伤害时采样。

SRD 还要求点燃区域内未穿戴或携带的可燃物。当前场景没有通用对象/燃烧 owner；范围内
存在任何登记地面物品时，在付款及 RNG 前以 `S2_SPELL_OBJECT_EFFECT_UNSUPPORTED` 拒绝。
支持场景沿有限场景合同，不包含未登记环境物体。不能把未知物品猜成不可燃，不能把点燃
交给通用 HP 输入。存在任何活动抗魔环境区域的场景同样在接受前拒绝
`S2_SPELL_AREA_ANTIMAGIC_UNSUPPORTED`，不让法术伤害穿过尚未采用的区域魔法语义。

真实 Counterspell 在原 `CAST_BEFORE_COMPLETION` 窗口执行；付款只发生一次，被反制不
退款、不创建伤害批次、不掷伤害或豁免。嵌套 Counterspell 继续引用准确原 cast 和窗口。
为保证原声明不会在付款后才遇到缺失的对象 owner，存在可用 Counterspell 时，声明先
以所有可能嵌套反制者的 `CAST_COMPLETED` 为种子，遍历已武装 Ready 的可达完成事件。
Ready attack 继续产生攻击者的 `ATTACK_COMPLETED`；受击者实际已准备 Shield 且有可用
一环位时，其 `CAST_COMPLETED` 也在原法术效果之前可达。原施法者只有同时具备嵌套
Counterspell 或上述 Shield 资格时，其完成事件才进入此提前发生的集合；不能把原法术
效果完成后的合法 Ready move 一并拒绝。当前 held Ready spell 释放不另产生完成触发。
遍历以事件种类和角色身份去重，有限闭合所有可达后继；遇到移动，或可能打倒非原点
持物目标的攻击，就在首次 RNG/付款前返回 `S2_SPELL_NESTED_OBJECT_EFFECT_UNSUPPORTED`。
原点施法者被真实嵌套 Ready 攻击打倒或杀死时，父施法在继续时保存 `INTERRUPTED` 与
`CASTER_INCAPACITATED`，保留已付 action/slot；不会掷伤害、创建 batch 或再次付款。
该终态不用于掩盖缺失的点燃消费者。

## 同一共享伤害与后继 owner

`SaveDamageBatch` 的来源为互斥的真实 monster action 或 `SpellDamageSource`。法术分支保存
原 cast frame、完整 spell identity、所选 slot、INT/PB 贡献；action 必须为空。不会伪造
`adventure.monster/actions` 身份或把施法当作怪物充能动作。

完整请求、所有版本、目标、健康、DEX/CON、已支持防御、强制后继容量及对象边界均先于
成本或 RNG 检查。声明接受后先处理真实反制；成功完成且目标非空才产生一次共享 d6 序列。
每个实际目标保留一项敏捷豁免裁定。塑形自动成功跳过 d20 并直接结算零伤。其余目标即使火焰免疫也照常豁免，成功先向下取半，再应用各自的火焰抗性、免疫或易伤。
角色防御当前仍为空；怪物使用原 stat block，未接入 Protection from Energy 或其他角色防御。

原始共享骰之后的 `SAVE_DAMAGE_ROLLED` 是准确待继续叶子，属于原 cast 的 child。
`CONTINUE_FLOW` 只消费未完成后缀：共同 DEX cut → 全部 packet 与健康计划 → 强制专注结束
及贡献协调 → 共同 CON cut → 失败专注批量结束 → 原 cast 完成及真实 Ready。
共享伤害、临时 HP、零 HP、死亡/掉物和专注复用同一健康与持续效果 owner。
空锥形也在声明时消耗一个动作和对应术位，仍需继续一次，伤害骰、豁免和伤害包均为空。玩家看到相同的继续操作，主持端保留实际目标记录。

## 类型化保存、恢复与验证


`SaveDamageBatch` 保留真实 cast 来源、方向、准确 frame、完整目标、共享原骰、用到的防御与专注意务。
命令、角色因果历史和场景事件均保存于同一 SQLite 业务事务。

读取和恢复检查完整原 source、cast/window/frame、INT/PB、目标、原骰、健康/角色因果
历史、强制余集和接受结果；未知、缺行、多行、孤儿或字段改变均拒绝。声明窗口、原始骰
暂停、伤害后 Ready 以及施法者死亡后的父继续点均可直接恢复，不重施法、重选资源、
重掷、隐式 PASS、重伤害或退款。根、子事件、版本和接受结果共同提交或回滚；调用方拥有事务。


`Schema2SpellSaveDamageCompositionTest` 与 `Schema2SpellSaveDamageRequestDigestTest` 核对作者声明和请求身份。`CampaignSculptSpellsIntegrationTest` 用真实成长后的法师在共享伤害已掷出时保存、结束并重开，核对保护选择、实际目标、余下豁免、术位和事务重试。`CampaignImprovedCriticalIntegrationTest` 验证护盾术反应使用原始攻击骰重新判定命中。[领域验收](../design/v2/domain-integration.md#可重复验收索引)
