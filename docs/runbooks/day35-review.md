# Day35 第五周复盘复现

加载项目 Java 21 环境，确认 Docker Linux 引擎可用。测试从 `deploy/versions.env` 取锁定 MySQL 和 Nacos 镜像，在隔离库执行显式 Flyway 迁移，启动独立库存与模拟支付进程。测试中的端口和密钥由本机运行生成。

```powershell
. ./scripts/env.ps1
$env:MAVEN_USER_HOME = Join-Path $PWD '.tools/maven-user'
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=OrderCreationIT#outboxFailureRollsBackAllPreviouslyWrittenFacts,InventoryReservationSagaIT#localApplyFailureKeepsRemoteReceiptRecoverableAndReplaysNoStock+appendFailureRollsBackOrderAndCouponBeforeAnyHttp,InventoryDiscoveryIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
```

这条命令选择 4 项集成用例。其他模块无匹配 IT 时的配置只用于本次方法筛选，普通测试仍执行。检查实际结果里的失败、错误、跳过和各测试类计数。生产库不执行这些测试约束、建库和提前到期操作。

| 用例 | 检查 |
|---|---|
| 单体 Outbox 失败 | 同一次请求后，订单、快照、券和本地库存恢复到请求前事实。 |
| Trade 库存命令追加失败 | 订单和券回滚，库存 HTTP 发送计数未增加。 |
| Trade 确认失败 | 库存已预占一件，订单仍待确认；原 ID 查回执后进入待支付，库存仍一件。 |
| 发现与重启 | 真实行锁拖慢库存时订单可查，默认调度继续；真实 Nacos 停启和库存实例替换后原命令恢复。 |

完整运行与观察步骤沿用 [Saga](day31-inventory-saga.md)、[服务发现](day32-discovery.md)、[隔离和熔断](day33-inventory-resilience.md)、[管理员核对](day34-reconciliation.md)。默认本地库存、回环远程库存及发现远程库存由既有 profiles 选择。应用启动检查、三库边界、原命令 ID 和取消墓碑要一并演示。

阅读 [服务拆分复盘](../architecture/week5-service-extraction-review.md)中的服务图，指出每个数据库的事务所有者，以及库存提交、Trade 确认和支付仲裁的顺序。随后按报告中的提交与日志核对证据。学习者本人操作时间、环境和输出另记。
