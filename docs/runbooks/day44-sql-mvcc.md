# Day44：SQL、MVCC 与查询次数实验

只使用 `deploy/versions.env` 锁定的真实 MySQL 8.4 镜像，在 Testcontainers 新建的 `cf_sql_mvcc` 库显式执行全部现有迁移。不连接演示库，不关闭外键，不新增生产索引或服务。测试类为 `OrderSqlMvccIT`，属于现有 `integration` profile；没有 Docker 或权限不足应失败，不能静默跳过。

## 运行与证据

Windows 项目根目录：

```powershell
. ./scripts/env.ps1
$env:MAVEN_USER_HOME = Join-Path (Get-Location) '.tools/maven-user'
./mvnw.cmd -B -ntp -pl backend/trade-service -am -Pintegration '-Dit.test=OrderSqlMvccIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
```

Linux/CI：

```bash
bash ./mvnw -B -ntp -pl backend/trade-service -am -Pintegration \
  -Dit.test=OrderSqlMvccIT -Dfailsafe.failIfNoSpecifiedTests=false verify
```

`failIfNoSpecifiedTests=false` 只允许被 `-am` 带入的 contracts 模块没有这个指定类；trade-service 必须实际报告六项实验零失败、零错误、零跳过。正常完整 CI 仍运行全部 IT 两次，无新增筛选或降低断言。日志以 `DAY44` 开头；每个成功场景打印实际值，`backend/trade-service/target/day44-sql-mvcc.json` 保存时序、连接号、服务端版本、夹具、索引及计划。`@AfterAll` 即使失败也可能输出部分 JSON，必须与 Failsafe 结果一起看，文件存在不等于通过。

夹具按每 500 行订单及对应快照/明细同一事务构造，固定为 100 买家、10,000 行订单、10,000 金额快照和 30,000 明细，订单 1/2 分别 1/5 行，其余 3 行。每第 20 行为 RESERVING，其余 PENDING_PAYMENT；时间从 2026-01-01 起按秒递增，买家轮转分布，事先执行 ANALYZE TABLE。另有 RC/RR 实验插入的两行及四行 receiver 更新。这是 SQL/读取模型夹具，直接插表，**没有**库存预占、支付、请求幂等或 Outbox，不能作为有效业务订单、交易闭环、生产分布或容量证明。

## 双事务怎么读

在独立连接 A/B 上先明确设置隔离级别，关闭 autocommit。A 首次读取订单 receiver 和待插入记录数量，B 更新同一订单并插入新记录、提交后，A 再读。所有后续步骤发生在 B commit 返回之后，没有用 sleep 猜测提交顺序。

| A 的动作 | RC 预期 | RR 预期 |
|---|---|---|
| 首次普通读 receiver | before | before |
| B 提交后普通读 | after | before |
| 新匹配记录数量，先 0 后再读 | 1 | 0 |
| `SELECT receiver ... FOR UPDATE` | after | after |
| 锁定读后再普通读，尚未自己写入 | after | before |
| `UPDATE ... SET receiver=CONCAT(receiver,'-own')` 后普通读 | after-own | after-own |

A 最后 rollback，验证 B 的 after 仍保留，A 的 own 修改不落库。另一个 RR 实验显式 START TRANSACTION，但不做表的一致性读；B 提交后 A 第一次读能看见 B，避免把“事务开始时间”误说成所有 RR 快照的产生时间。

RR 一致性读通常依靠旧版本重建；当前读、DML 和自己写过的数据有不同可见性，不能说整个事务永远只能看见开始时的全库状态。本实验验证的是观测值，没有直接取证 undo 页、purge 或历史链内部结构。[MySQL 一致性读](https://dev.mysql.com/doc/refman/8.4/en/innodb-consistent-read.html)、[锁定读](https://dev.mysql.com/doc/refman/8.4/en/innodb-locking-reads.html)。

## 锁等待不是“线程慢了”

A 按主键 UPDATE 第 4 行持有 X 锁；B 的另一真实连接提交相同主键 UPDATE。测试专用 root 观察连接关联 `data_lock_waits`、`data_locks`、`threads`，按 A/B 的 CONNECTION_ID 过滤，确认等待关系、trade_order、PRIMARY 和 X 锁，且 B Future 尚未完成，然后才提交 A。B 更新受影响行数必须为 1，最后 receiver 为 lock-A+B。

轮询间隔 20ms、等待可见性预算 10s、MySQL 锁等待上限 15s、SQL 查询上限 20s，是实验的失败边界，不是系统 SLA；时序 JSON 的 elapsedMicros 是驱动累计时间，并非精确的服务端锁等待时长。finally 回滚 A 释放锁。只有测试容器观察连接使用 root，应用配置和权限不改。[Performance Schema 等待表](https://dev.mysql.com/doc/refman/8.4/en/performance-schema-data-lock-waits-table.html)。本日只验证主键冲突，不把它泛化成范围 next-key/gap lock、死锁、所有 RC/RR 差异或扫描公平性验证。

## EXPLAIN 与 N+1 的边界

保存三条查询的传统 EXPLAIN、FORMAT=JSON、EXPLAIN ANALYZE：现有订单详情第一条 SQL；候选买家分页 SQL（当前没有列表 API）；现有 Saga 超时扫描 SQL。索引来自 SHOW INDEX，**不强制指定优化器必须选某个索引**。估计 rows/cost 与实际执行 rows/time 分开看；EXPLAIN ANALYZE 真正执行查询，但单次、已预热的诊断读不是 HTTP P95 或吞吐测量。本日不调整索引，热点优化留给 Day45。[MySQL EXPLAIN](https://dev.mysql.com/doc/refman/8.4/en/explain.html)。

查询计数使用同一个 Spring 事务绑定连接的 `SHOW SESSION STATUS LIKE 'Com_select'` 前后差值，中间调用真实、经 Spring 代理的 `OrderService.get`，不模拟 JDBC，也不引入 SQL 代理框架。测试上下文注入买家身份以调用服务，**不**替代 HTTP/JWT 验签或权限验收。SHOW 不计入 Com_select；连接启动、夹具写入和计数查询不混入详情 SELECT 数。[MySQL 会话状态变量](https://dev.mysql.com/doc/refman/8.4/en/server-status-variables.html)。

断言 1 行与 5 行明细详情均 3 个 SELECT；循环取 10 单是 30 个 SELECT。前者说明没有逐明细查询，后者识别逐订单详情调用的 3N 增长。没有新增列表 API，没有声称全仓库无 N+1；未来列表若直接循环调用详情，应考虑专用批量读取并重新测量，本日不提前实现。一次事务循环和多次 HTTP 请求的延迟也不能互换。

## 复现与学习清单

阅读 `OrderService.view` 的三条 SQL、V9 买家索引与 V19 状态时间索引，对照本次真实 JSON 和事务时序。学习者可在一次性本地测试库手工开两个 SQL 会话，按上述 A/B 提交顺序复现；不要在个人长期数据或运行中的服务库执行实验写入。本人学习复现仍单独待办，不冒充用户已操作。

结果见 [Day44 进度](../progress/day-44.md)和 [证据目录](../reports/day44/)。历史池超时/释放失败、四项中危、券 EXPIRED、扫描公平性、全程读体截止、旧 Outbox/Day23 规范化、Redis 安装未决停入场等边界继续保留；本日没有修复这些问题。
