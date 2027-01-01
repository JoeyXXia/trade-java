# Day44：SQL 与 MVCC 实验

实施日期：2027-01-01；只推进 Day44，不提前做 Day45 索引优化。

## 开工核对与最小范围

阅读三份 `docs/planning`、Day1 约束、Day43 进度及真实结项证据，核对根目录、父目录与仓库无适用 AGENTS.md。开工 main 为 `448e42b74570fbdcd614504237aa922e763a76e3`，与 GitHub 一致；最新 CI53065361103 completed/success，无在途运行。该 CI 恢复了 Day43 结项；更早 53063299280 的 Maven Central429/连接器403历史保留，不能把它改写成业务测试失败或与新成功混记。

当前 `OrderService.view` 分三条 SQL 读订单、金额快照与明细，详情无列表 API；V9 有 `(buyer_id,id)`，V19 有 `(state,created_at,id)`。既有 PricingIT 的 RR 重放场景不能代替完整 T14。今天只增加真实 MySQL 实验、服务查询计数与解释材料，不更改生产 SQL/索引、schema、业务状态、依赖或权限。

三组独立审查：

1. `OrderSqlMvccIT`：锁定真实引擎、显式迁移、10,000 行读取模型夹具、RC/RR 双连接、快照产生与锁等待实验。
2. 同类中的 EXPLAIN/EXPLAIN ANALYZE、实际 Spring 服务调用 Com_select 计数及 CI JSON 归档路径；不引入 SQL 代理框架。
3. 本进度、[运行说明](../runbooks/day44-sql-mvcc.md)、[原始证据](../reports/day44/)、每日计划和 README 入口。

## 可观察验收

- RC 在 B 提交后普通读看到新 receiver 与新匹配行；RR 保持首次一致性读的值。
- RR 锁定读见新值，随后未写入的普通读仍见原快照；DML 基于最新行更新，自己可读，rollback 后不覆盖 B 提交。
- 显式 BEGIN、首次表一致性读之前的 B 提交可见；不能把 BEGIN 一概等同快照产生。
- Performance Schema 明确暴露 B 被 A 的主键 X 锁阻塞，A commit 后 B 完成，最终值包含两次更新。
- 保存固定夹具的真实索引/估计与实际计划；真实详情 1/5 明细的查询次数固定，循环 10 单可识别线性增长。

最可能失败的边界：事务先后与自动提交设置、观察账户权限、会话统计是否落在同一连接、MySQL 统计导致计划变化。测试不用时间延迟猜测 B 提交；锁等待以引擎数据证明；不硬编码优化器必须选择的索引。

## 验证记录

首次定向构建 30.578 秒失败于 testCompile：测试误写 `Price.items()`，现有字段实际为 `lines()`；尚未运行新实验，保留本机 `.tools/day44-local-initial.txt`，修正后重新执行。生产代码无变更。

第二次定向执行已启动真实 MySQL 和应用；夹具仍逐行自动提交，进度检查时为 3,923 行订单/10,500 明细。核实本轮测试 JVM PID38100 后主动终止，Failsafe 记录 fork 异常、退出失败，六项实验未完成，不计通过。仅将测试夹具改为每 500 行订单及对应快照/明细同一事务；同时把新匹配记录观察明确写为 BETWEEN 范围查询。本机完整日志为 `.tools/day44-local-fixed.txt`。没有降低数据量、关闭持久化或改数据库参数，不填优化倍数。

第三次运行使用 [运行说明](../runbooks/day44-sql-mvcc.md)中的定向命令，2027-01-01 15:04:04 完成，reactor **1分48秒**。真实 MySQL 8.4.13 的六项 IT、trade-service 十项普通检查全部通过，失败/错误/跳过均 0；这是定向模块构建，不称本机全量。[逐类结果与 LF 源码指纹](../reports/day44/local-verification.json)、[原始实验 JSON](../reports/day44/local-sql-mvcc.json)、[前两次失败/取消摘要](../reports/day44/earlier-attempts.txt)归档。完整日志仅留本机 `.tools`，不上传夹具凭据。

RC 观察 before→after、新匹配行 0→1；RR before→before、0→0，锁定读 after、再普通读 before、自己写后 after-own，回滚后 B 的 after 保留。RR BEGIN 后首次表读之前的提交可见。P_S 实际记录 `trade_order:PRIMARY:X,REC_NOT_GAP` 等待，确认后提交 A，B 完成且最终 lock-A+B；记录的是驱动时序，不据此声称精确数据库锁等待分位数。

订单详情 1/5 明细均 3 个服务端 SELECT，循环十单 30 个，识别逐单调用的 3N 增长。三条诊断查询本机计划分别为 PRIMARY/const、ix_order_buyer/ref 倒序、ix_trade_order_state_created/range；原始 JSON 同时保留估计 rows/cost 和 ANALYZE 实际行数/时间。本次候选分页不是已有 API；没有调整索引或发布生产性能改善数字。

原有完整 CI 将独立核验两次全 reactor，当前不预填远程成功。

## 范围与学习边界

读取夹具直接写入一次性库，不构成有效业务订单，不伪造库存/支付/Outbox。测试上下文买家身份不替代 HTTP JWT/权限验收；root 仅观察测试容器 Performance Schema。EXPLAIN 估计不等于延迟，单次 ANALYZE 不等于 P95，不声称容量提升；本日未观测 undo 页、范围锁/死锁、purge 或生产数据。

个人双会话复现和 v0.1 学习清单仍待本人完成。Day10/20 释放失败、Day40/41 池超时、四项中危、旧调度告警、券 EXPIRED、扫描公平性、全程读体截止、旧 Outbox/Day23 规范化、Redis 未决安装停入场等历史边界不由本日实验消除。不改用户 `.gitignore`、面试知识库、旧手册/生成器，不改任何定时任务时间或其他项目任务，不新建/移动标签。
