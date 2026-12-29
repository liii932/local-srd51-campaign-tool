# SQLite 应用与旧 MySQL 资料保管

当前应用使用 SQLite。构建、运行和日常测试都可以在没有 MySQL 服务的环境中进行。维护旧数据时，根据实例的迁移账本选择对应的源码、SQL 和运行制品。

## 当前应用

| 要核对的问题 | 从哪里查 |
|---|---|
| 应用需要哪些驱动和资源 | [构建配置](../../../pom.xml)和[依赖清单](storage-data-map-and-rollout.md#mysql-dependency-inventory)列出应用依赖、共享代码及已退出的装配。 |
| 原有操作在工作台哪里执行 | [领域索引](domain-integration.md#sqlite-retained-capabilities)对照用户操作、服务、存储和测试。例如，DM 可以在焦点裁定场景中直接安置角色，也可以让检定结果决定位置。 |
| 运行及故障恢复使用哪些数据 | 每个活动战役有自己的工作库，存放冻结规则、状态、完整历史和收据。打开文件时建立新运行，同版故障恢复沿用原库。见[运行合同](../../storage-vitality-loop.md)。 |
| 如何验证无 MySQL 的交付环境 | [候选验收](../../testing.md#mysql-free-acceptance)涵盖依赖解析、WAR、外部 Tomcat、文件移机和原库恢复。日常改动按[测试指南](../../testing.md#1-聚焦测试)选择受影响的用例。 |

未指定存储根时，应用从 Tomcat 运行用户的 `user.home` 解析私有目录。目录不可用、已被占用或无法初始化时，先查[配置](../../configuration.md)和[故障排查](../../troubleshooting.md)。发布候选的检查与实际替换步骤见[部署指南](../../deployment.md)。

## 规则材料的用途

- **可玩战役。** 标准组合使用 WAR 随附的四个有序原包。自定义组合使用本机规则库中已接受的原包。打开当前应用模型的格式 5 文件时重新核对组合，运行中和同版原库恢复时使用战役内的冻结材料。见[规则存储与版本](rule-storage-and-versioning.md)。
- **离线作者目录。** 完整 SRD 的 DRAFT 目录收录 18 项语言和 37 项工具。[独立作者向量](../../rules/language-author-package.md#独立验证)逐项核对稳定键、显示名、说明、分类、来源页和排序。两类目录合计编码为 55 条定义、110 条属性、零关系。工具目录用于[熟练引用](../../rules/tool-catalog-partition.md)。这份目录不能直接作为战役规则包导入。
- **旧库记录。** 读取原双分区安装、接受或运行镜像时，按[原分区合同](../../rules/language-partition-equivalence.md)核对记录及来源。旧存档和内部归档片段由写入它们的版本解释。

## 保管旧数据

[数据库说明](../../database.md)列出运行库和来源库分别需要保管的迁移、原包、账本、版本和账号资料。保留实例时维持已应用迁移及校验和。备份和还原遵循[恢复指南](../../backup-and-restore.md#原-mysql-存档)。真实数据导出、迁移、账号调整、删除及生产替换分别确认目标和授权。

相关议题包括 [#81 数据库范围](https://github.com/liii932/local-srd51-campaign-tool/issues/81)、[#47 SRD 机制](https://github.com/liii932/local-srd51-campaign-tool/issues/47)和 [#62 局域网设备接入](https://github.com/liii932/local-srd51-campaign-tool/issues/62)。
