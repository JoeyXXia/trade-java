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

## 完整远程验收与结项

三组正常提交为 [59c0d7c 实验](https://github.com/JoeyXXia/trade-java/commit/59c0d7c1ae3440f3046febc4da1a8cd43d3672ea)、[d76bdc9 归档与复现](https://github.com/JoeyXXia/trade-java/commit/d76bdc974d49b224a46a45e898e6839ce22903e7)、[29794ae 本机证据](https://github.com/JoeyXXia/trade-java/commit/29794aeeb6b6958036b8b9963b705c92d1735428)，已正常推送 main。受测源为 `29794aeeb6b6958036b8b9963b705c92d1735428`。[CI53104649627](https://github.com/JoeyXXia/trade-java/actions/runs/53104649627) attempt1 已独立核对 completed/success，updated_at 为 **2027-01-01T07:48:58Z（北京时间15:48:58）**；checks164445009440、integration164445372140 均成功。

两次完整 reactor 分别 **21分08秒 / 19分02秒**，每轮 Trade203、Inventory8、provider8，共 **219项真实IT及17项普通检查**，逐类失败/错误/跳过均0。新增 SQL 类两轮均六项通过，类级耗时25.59秒/28.08秒，不当作 SQL 查询延迟；前端10文件33项、构建3.12秒及原 high 审计门槛通过，四项中危保留。[逐类 CI 结果](../reports/day44/ci-verification.json)、[实际日志摘录](../reports/day44/ci-final-summary.txt)归档，不以本机结果替代远程。

[第一轮 SQL 原始观察](../reports/day44/ci-round-1-sql-observations.json)和[第二轮](../reports/day44/ci-round-2-sql-observations.json)均保留 RC/RR、BEGIN/首次读、真实主键 X 等待、所有计划/索引、3/3/30 SELECT 计数。两轮旧 Day43 观测仍通过：Linux Testcontainers 受控 host forwarding 下真实 Prometheus 三目标 up1、六队列、Grafana 八面板及数据源查询；真实失败下单的 MQ/Inventory trace、回执、默认诊断隔离、低基数标签及 SQL 故障 NaN/恢复等均通过。不称生产 Linux Compose、容量或全链路 spans 验收。

原 Day41 压力类随全量回归重跑：[本次 CI 第一轮原始样本](../reports/day44/ci-round-1-load.json)、[第二轮](../reports/day44/ci-round-2-load.json)独立保留。100/200/500 档第一轮受理5/12/18、429为95/188/482、各确认4单、释放1/8/14；第二轮受理4/11/13、429为96/189/487、各确认4、释放0/7/9；六档系统错误/未决均0。仍为既有小额度实验配置的回归，不替换 Day41、不证明默认8/128或整站容量。旧库存500档两轮均125 RESERVED/375不足，125个唯一预占全部释放对账；重复释放请求500不等于500个订单。

本次日志匹配36行 scheduled task error、178行 closed connection，行数不是独立事故数，没有声称修复。Day40/41及更早的池超时、释放失败与其他历史边界继续保留。没有做索引优化、JFR 或连接池治理，不预支 Day45–47。

收尾前正常 fetch，main 与受测源一致、无分叉；实际 ls-remote 逐一核对 v0.2–v0.6 对象和 peeled 目标与 Day43 原证据相同，未移动或新增标签。结项仅补本日文档/真实 CI 数据，运行代码、测试、部署、前端及 CI 配置与受测源保持一致；结项文档的独立 CI 另行跟踪，不预填结果、不为每次绿色状态循环提交。

Day44 工程及必要验收完成，本轮不开始 Day45。下次先核对结项独立 CI 与在途工作，失败先续 Day44；确认完成后再选择最早未完 Day45。本人双会话复现单列待办，不冒充用户已操作。

## 范围与学习边界

读取夹具直接写入一次性库，不构成有效业务订单，不伪造库存/支付/Outbox。测试上下文买家身份不替代 HTTP JWT/权限验收；root 仅观察测试容器 Performance Schema。EXPLAIN 估计不等于延迟，单次 ANALYZE 不等于 P95，不声称容量提升；本日未观测 undo 页、范围锁/死锁、purge 或生产数据。

个人双会话复现和 v0.1 学习清单仍待本人完成。Day10/20 释放失败、Day40/41 池超时、四项中危、旧调度告警、券 EXPIRED、扫描公平性、全程读体截止、旧 Outbox/Day23 规范化、Redis 未决安装停入场等历史边界不由本日实验消除。不改用户 `.gitignore`、面试知识库、旧手册/生成器，不改任何定时任务时间或其他项目任务，不新建/移动标签。
