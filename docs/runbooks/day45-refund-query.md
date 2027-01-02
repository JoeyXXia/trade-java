# Day45：退款待处理扫描索引与实测

本日只针对 `RefundSweep` 的现有 SQL；不新增列表 API、不重写订单查询或退款状态机。候选显式迁移 V27 在 `trade_refund` 增加非唯一 `(state,order_id)` 索引。实验结果和采用状态以 [Day45 进度](../progress/day-45.md)为准；不能单凭本运行说明视作验证成功。

```sql
SELECT r.order_id,o.buyer_id
FROM trade_refund r JOIN trade_order o ON o.id=r.order_id
WHERE r.state='REQUESTED'
ORDER BY r.order_id LIMIT 50;
```

旧表有订单主键、退款号/支付号/事件号唯一索引，没有 state 前缀。已完成记录多、待处理很少且在高订单号处时，旧计划可能遍历大量历史记录。索引将 state 的等值条件放最左，之后按 order_id 排序，退款侧只需这两列，buyer_id 仍由本服务 trade_order 主键读取。InnoDB 二级索引本来就包含主键；这里显式写 order_id 表达查询顺序，并不是额外复制一个独立订单索引。[MySQL 组合索引](https://dev.mysql.com/doc/refman/8.4/en/multiple-column-indexes.html)。

## 真实实验怎么运行

Docker Linux 引擎、锁定 JDK21/Maven、已有项目依赖即可，不安装新工具。测试类 `RefundQueryPerformanceIT` 使用一次性 `cf_refund_perf` MySQL 容器；先显式迁移 V26，构造数据，再由 Flyway 真正升级 V27。没有 Docker 应失败，不能用 H2/mock/跳过替代。

```powershell
. ./scripts/env.ps1
$env:MAVEN_USER_HOME = Join-Path (Get-Location) '.tools/maven-user'
./mvnw.cmd -B -ntp -pl backend/trade-service -am -Pintegration '-Dit.test=RefundQueryPerformanceIT,RefundFlowIT,ReturnFlowIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
```

Linux/CI：

```bash
bash ./mvnw -B -ntp -pl backend/trade-service -am -Pintegration \
  -Dit.test=RefundQueryPerformanceIT,RefundFlowIT,ReturnFlowIT \
  -Dfailsafe.failIfNoSpecifiedTests=false verify
```

该开关只允许被 `-am` 带入而没有指定类的模块；必须在 Failsafe 中看到指定真实 IT 数量、零失败/错误/跳过。完整 CI 不加筛选，仍运行原有两次全 reactor。JSON 在 `backend/trade-service/target/day45-refund-query.json`，每阶段 `DAY45 PHASE` 打印实际数据。失败时 JSON 可能只有部分阶段，必须结合 JUnit/Failsafe 结果判断。

夹具用集合式 SQL 生成 101,000 订单、支付意图及支付记录；100,000 退款中 99,900 SUCCEEDED、100 REQUESTED 位于尾部，额外 1,000 已支付订单用于测插入。使用真实 FK/CHECK/唯一约束，没有关闭持久化或检查。时间、编号、分布固定。这是人工构造的稀疏尾部队列，不是线上分布，不含库存/Provider账本/Outbox，也不构成完整有效业务订单。

## 比较口径与写入代价

四个阶段 A1/B1/A2/B2：

1. V26 真正没有索引，测 A1。
2. Flyway 执行 V27，测 B1，并记录包括 Flyway 在内的升级耗时。
3. 只在本测试容器物理 DROP 新索引，测 A2。
4. 以同一份 V27 DDL 重新创建索引，测 B2，最后 validate 及 migrate 无待执行项。

第三、四步是一次性实验反转，**不是部署操作**，没有自动回滚/repair/删历史迁移的流程。数据和原 SQL 不变，源码守卫要求测试 SQL 与 `RefundSweep.java` 中原字面量相同；没有 FORCE INDEX。每阶段单连接、单客户端，先预热5次，再25次计时，完整消费50行结果。样本保存原顺序，P50/P95用 nearest rank；25样本不是生产尾延迟认证，也不比较跨硬件环境的绝对延迟。

“预热”只表示已经运行5次相同查询，不保证全部数据驻留内存。本机首轮实际 buffer pool 为16MiB、`innodb_flush_log_at_trx_commit=1`、`sync_binlog=1`，沿用测试容器配置，未为追求结果放松刷盘；具体环境以各次 JSON 为准，不能当作生产配置或所有 MySQL 的默认值。

另一次同 SQL 的 `Handler_read_key/next/prev/rnd_next` 会话差值记录引擎遍历请求，作为结构性回归检查；它不是物理页 I/O，也不等同慢日志 rows_examined。EXPLAIN 的估计 rows/cost、ANALYZE 的实际迭代行数/时间、客户端完整查询耗时分别保存，不能互相替代。[MySQL EXPLAIN](https://dev.mysql.com/doc/refman/8.4/en/explain.html)。

写入测每阶段各5个真实提交批次：插入1,000退款；更新1,000历史退款到 REQUESTED。计时包括 SQL 与 commit，之后在计时外清理/还原；每次检查总行数和100条待处理恢复。结果包含 FK、CHECK、其他唯一索引和提交成本，不是单独的索引 CPU 成本；不能因一次写入更快就说“索引没有写代价”。A2 确实删除物理索引，没有用不可见索引冒充无写入维护。[不可见索引仍会维护](https://dev.mysql.com/doc/refman/8.4/en/invisible-indexes.html)。

空间记录 ANALYZE 后 `mysql.innodb_index_stats` 的 size 页面统计及页大小，不声称整个表空间/redo/undo/磁盘占用精确差值。该观察连接使用测试容器 root，应用权限不变。JSON同时记录实际 MySQL 版本、buffer pool、刷盘配置和 JVM/OS 等上下文；不把 Java availableProcessors 当成物理 CPU 型号。

验收不硬编码毫秒改善阈值；确认两轮物理有索引时的遍历请求更少，返回相同50个订单号。另一个真实事务验证处理首50后可读次50、全部完成后空页、回滚恢复100条、索引非唯一及支付/退款映射不变。退款/退货原 IT 及完整 CI 验证业务行为。

## 显式迁移与运维边界

沿用 `scripts/migrate-day2.ps1 -Action info/migrate/validate` 和原私有迁移配置，将 Trade 显式升级 V27；应用启动不会自动迁移、clean 或重建库。Inventory/Provider 没有跨库变更。已有 V26 应用语义兼容，但历史数据量、长事务和并发 DDL 的实际维护窗口需另行评估，本实验未作生产认证。

V27 只增加普通二级索引，采用 INPLACE/LOCK=NONE；这不保证完全不阻塞，仍可能等待 metadata lock、占用 I/O/空间和在线日志。失败先保留 Flyway/数据库实际状态并诊断，不自动 repair、DROP 或反复重放 DDL。不要在真实库运行测试的 A/B DROP/CREATE 步骤。[MySQL 在线 DDL 支持与限制](https://dev.mysql.com/doc/refman/8.4/en/innodb-online-ddl-operations.html)。

本日不修复队列扫描公平性或永久依赖失败，不调整连接池/重试，不做 JFR。未实现深分页接口；只能解释 OFFSET 会跳过记录、keyset 需要稳定排序及游标语义，不能把不存在的 API 写成优化成果。Day46/47另行推进，历史失败和未测项保留。
