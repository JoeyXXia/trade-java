# Day42 第六周复盘复现

先阅读 [状态与故障窗口](../architecture/week6-flash-sale-correctness.md)，指出每个成功/未知返回依赖的持久证据。当前独立引擎和六个业务 profile 的运行参数继续使用 [Day39](day39-flash-sale-recovery.md)、[Day40](day40-redis-rebuild.md)、[Day41](day41-flash-sale-load.md)。无新部署服务或框架。

## 定向反例

在项目根目录加载现有 Java21、可用 Docker Linux 引擎。以下从现有测试选取 13 项，不新增镜像/依赖或修改断言。MySQL/Redis/MQ 均为锁定真实引擎，Inventory 和 provider 启动独立 JAR。隔离测试会建临时库、约束、活动、topic 并注入丢回复/强杀，不能指向生产库。

```powershell
. ./scripts/env.ps1
$env:MAVEN_USER_HOME = Join-Path $PWD '.tools/maven-user'
docker info --format '{{.OSType}} {{.ServerVersion}}'
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=FlashSaleAdmissionIT#eightConcurrentRetriesConsumeOneTokenAndKeepTheOriginalDecision+unknownReplyIsQueriedByTheSameDurableAttemptWithoutAnotherDebit+lostInitializationReplyDoesNotRefillAndMissingLedgerFailsClosed,FlashSaleOrdersIT#queuedRequestCreatesOneOrderFromRealRepeatedMessagesAtTheActivityPrice+consumerRollbackRewindsTheRealQueueAndDoesNotLeaveAnOrderOrQuota,FlashSaleRecoveryIT#aRealTradeProcessKilledAfterLuaCommitRecoversTheSameDurableCheckout+aLostReleaseReplyKeepsSqlQualificationUntilTheOriginalReturnIsConfirmed+sqlFinalizationFailureDoesNotDoubleReturnTheTokenOrDatabaseAllocation+rebuildAfterActualRedisFlushPreservesPaidAllocationAndFencesOldMqAndCommands+aMissingInstalledLedgerIsNeverAutomaticallyReinitialized+lostOpenReplyLeavesSqlPausedUntilTheSameInstalledEpochIsConfirmed+concurrentRebuildersDispatchOnlyOneInstallForTheDurableSnapshot,FlashSaleAdmissionClusterIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
```

`failsafe.failIfNoSpecifiedTests=false` 仅允许本次跨模块方法筛选时未匹配的模块结束，不代表容器不可用时跳过；须核对实际四类计数为 Admission3、Orders2、Recovery7、Cluster1，以及失败/错误/跳过。普通检查照常运行。结果未通过时不发布标签。

复跑强杀与恢复测试提前到期并主动驱动 worker/扫描，证明该状态转换及原号效果，不证明默认自然恢复时间。Day41 自然后台三档测量另有原始数据，不能把这次定向测试时间当作新的容量测量。独立 JVM 与引擎启动也包含在 Maven 耗时中。

## 审查和版本核对

按 Lua 表逐一解释 NOT_STARTED 不记终局、原号 RETURNED/CANCELED 墓碑、未决时持有 SQL 资格、新 epoch PAUSED 安装及 OPEN 顺序。检查 V22–V26 的 CHECK/唯一键与服务条件一致，所有跨资源调用有持久原 ID 和回执依据。再核对 [Day41 原始报告](../reports/day41/local/load-report.md)与两个 CI 轮次，说明请求分母、预期拒绝和系统错误差别。

初始复盘候选仅提交文档和实际证据，backend/web/deploy/POM/.mvn/.github/scripts 树与基线 `5dab80aa5d0fbcaa31e17c3d6c8a37486b19d185` 相同，原始基线记录保留。候选 CI 新发现 ws 高危后，仅允许 web/package-lock.json 中该包的补丁、下载地址和完整性值变化，其余上述路径须与基线相同；前端完整测试、构建和原 high 审计门槛重新通过。新链接存在、状态表方法名有对应源定义、压测汇总与原 JSON 一致，再记录实际检查结果。

v0.6 只在必要真实验收通过后创建注释工程标签，正常推送，不强推或移动任何历史标签。目标与对象用 `git ls-remote --tags origin 'v0.*'` 核对。应用构件继续 SNAPSHOT，不为文档版本批量升依赖。源码/复盘候选 CI、标签 CI 和结项文档 CI 分开记录；未完成的运行保持待确认。第一周学习复现和 v0.1 不补签，用户 PDF/手册与定时配置不在本日修改范围。
