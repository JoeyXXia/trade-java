# Day45：慢 SQL 优化——退款待处理扫描

实施日期：2027-01-02。用户手动要求推进一天，本轮只做 Day45，不改变工作日定时任务时间，不提前做 Day46。

## 开工与最小方案

已阅读总计划、56天计划、协作手册、Day1约束、Day44代码与证据。根目录/父目录和仓库无适用 AGENTS.md。GitHub main 为 `c28b6ce61d0fd0b5a4909c7cefe560933706899e`，与本机一致。Day44结项独立 [CI53109347832](https://github.com/JoeyXXia/trade-java/actions/runs/53109347832) completed/success，updated_at为2027-01-01T08:25:45Z；没有在途工作，故本轮选最早未完 Day45。

当前 `RefundSweep` 按 REQUESTED、order_id 排序取50，`trade_refund` 没有 state 前缀索引。Day44订单详情3条点查和候选分页不能直接当作已测慢热点；本日选择已有退款扫描 SQL，先在固定稀疏历史数据上建立真实基线，再决定是否采用最小索引。没有新建列表API或扩展交易行为。

三组独立审查：

1. `RefundQueryPerformanceIT`：固定真实 MySQL 数据、原 SQL 同步守卫、相同负载 A/B/A/B 及原始样本。
2. 候选 `V27__refund_pending_scan_index.sql`：仅非唯一 `(state,order_id)`；真实升级、结果顺序/空页/退款回归及写入和空间成本。
3. CI 的 JSON 归档、[复现与迁移说明](../runbooks/day45-refund-query.md)、本进度、[证据目录](../reports/day45/)、计划入口。

保持不变量：只索引优化，不改退款状态、金额、支付映射、锁顺序或事务边界；不跨服务读写；显式迁移不清库；固定版本，无新服务/框架。

## 验收条件与边界

- 索引前后均返回同样的首50个待处理退款；更新后次50、空队列和回滚恢复正确。
- 原 SQL、数据、负载及样本口径相同，保存实际客户端延迟、Handler计数与所有计划，不用估计成本代替时间。
- A1/B1/A2/B2 真正物理无/有索引，复测遍历成本变化，不把不可见索引当无写入成本。
- 记录真实提交的1,000行插入与状态更新原始耗时、索引页面统计；不预填“无写损耗”。
- 真实退款/退货流程和原两次完整 CI 通过，迁移二次执行为no-op且无事实改变。

主要风险是构造分布与真实流量差别、预热/缓存/执行顺序、DDL metadata lock及写放大。100,000条退款中99,900历史成功、100待处理在尾部，是人工队列场景；并非线上数据或整站容量认证。SQL夹具没有库存/Provider/Outbox业务闭环。本机测量见下节，远程结果独立核验。

## 实际实现与本机验收

采用 V27 增加非唯一 `(state,order_id)` 二级索引，保留现有 RefundSweep SQL、事务/业务规则和其他索引。旧 V1–V26 不修改；沿用显式迁移入口，启动不迁移/清库。INPLACE/LOCK=NONE 不消除 metadata lock，本实验没有验证生产并发 DDL 窗口。没有依赖升级或新框架。

首轮命令见[运行说明](../runbooks/day45-refund-query.md)，指定 RefundQueryPerformanceIT/RefundFlowIT/ReturnFlowIT，2027-01-02 12:09:57 完成 **3分35秒**：11项真实IT（2实验、5退款、4退货）及10项普通检查，零失败/错误/跳过。随后审查补强每次真实写入/清理确实影响1000行的断言，并输出 CI 环境元数据；相同 SQL/数据/DDL 不变。指定 RefundQueryPerformanceIT/MySqlMigrationIT 于12:13:06完成 **2分39秒**：9项真实IT（2实验、7原迁移）及10项普通检查，同样全过；不是本机全 reactor。[逐类结果、硬件与LF源码指纹](../reports/day45/local-verification.json)保存，两次均真实成功，没有把未执行项算成通过。

首轮数据独立[归档](../reports/day45/local-initial-query.json)，最终源的[原始读写样本与计划](../reports/day45/local-query.json)和[测量表](../reports/day45/local-measurements.md)保留，不挑最好数字替换最晚版本。最终 A1/B1/A2/B2 读取 P95 依次 **98.007 / 1.741 / 117.865 / 2.032 ms**，同一50条结果不变；单次相同查询 Handler_read_next **99,949 / 49 / 99,949 / 49**，这是引擎遍历请求而非物理页 I/O 或精确 rows_examined。客户端全结果消费与 EXPLAIN/ANALYZE 分开记录，没有用估计值冒充实测。

最终1000行真实提交插入P50依次72.076/122.454/69.608/84.652ms，状态更新56.313/69.582/67.245/67.302ms；每项只有5个样本，包含FK/CHECK/其他索引和刷盘，不能隔离成新增索引的精确写损耗百分比。新增索引两次统计均224页，页大小16384，约3.5MiB为持久化size页面统计，不是整个文件/redo/undo磁盘增量。完整样本、DDL耗时和索引计划见原始 JSON。

环境实际为 AMD Ryzen 7 5800H、16逻辑处理器、物理内存17024741376字节；Docker29.9.3/WSL2 Linux6.6.87.2、16可见CPU/8248303616字节内存。JDK21.0.13，MySQL8.4.13锁定digest，buffer pool **16MiB**，刷盘参数1/1。只做5次查询预热，不保证数据全驻留；无并发业务或HTTP链路，不向生产配置/容量泛化。这些是本次环境观测，不是版本通用默认值。

真实迁移V26→V27、二次migrate无动作、真实物理 A/B 反转，以及首50/次50/空页/回滚恢复100条、支付映射和非唯一索引均已验证。索引由本机实测支持采用；上述仅为本机证据，完整远程结果独立记录于下节。

## 完整远程验收与结项

已正常提交并推送 [cd76c27 索引与实验](https://github.com/JoeyXXia/trade-java/commit/cd76c27a56b252fa6f979918e67c2032eed51f25)、[33ce010 复现与本机证据](https://github.com/JoeyXXia/trade-java/commit/33ce01094f7f9f2c8285448e0d80498669ac88e7)。受测源为 `33ce01094f7f9f2c8285448e0d80498669ac88e7`。[CI53246817416](https://github.com/JoeyXXia/trade-java/actions/runs/53246817416) attempt1 已独立核对 completed/success，updated_at为 **2027-01-02T04:56:16Z（北京时间12:56:16）**；checks164894698226、integration164895176429均成功。

两次完整 reactor 分别 **20分03秒 / 18分56秒**，每轮 Trade205、Inventory8、provider8，共 **221项真实IT及17项普通检查**，逐类失败/错误/跳过均0。新增退款实验类两轮均2项通过，类级耗时32.25秒/31.64秒不当作查询延迟。前端10文件33项、构建3.63秒和原 high 审计门槛通过，四项中危保留。[逐类验证 JSON](../reports/day45/ci-verification.json)与[实际日志摘录](../reports/day45/ci-final-summary.txt)归档。

[第一轮远程原始读写/计划/环境](../reports/day45/ci-round-1-refund-query.json)保存A1/B1/A2/B2读取P95 **100.381/0.814/99.669/0.705ms**；[第二轮](../reports/day45/ci-round-2-refund-query.json)为 **100.485/0.790/99.282/0.681ms**。两轮均返回同一50条结果，Handler_read_next均99949/49/99949/49，实际提交写入/更新原始5样本、空间统计、所有计划及队列语义都保留。Linux CI 实际Java21.0.13.1、4个JVM可见处理器、16MiB buffer pool/刷盘1/1；不能和本机绝对延迟混成一个对比。完整 target JSON 还在本次工作流artifact；没有从未打印的日志字段伪造远程DDL精确耗时。

本机旧计划 EXPLAIN 估计rows=50，但 ANALYZE 实际主键遍历99950行后才得到50条待处理；新计划退款侧为覆盖索引查询，实际取50行，订单侧仍50次主键读取。这个差异同时说明估计行数、实际迭代次数和客户端延迟不可混用。没有新增 API、深分页实现、业务吞吐或生产性能认证。

两轮旧 Day44 RC/RR/锁等待及3/3/30查询计数均过；Day43真实 Prometheus三个目标up1、六队列、Grafana八面板与数据源查询、跨MQ失败订单/Inventory同trace回执及NaN恢复等均过，Linux使用Testcontainers受控host forwarding，不称生产Linux Compose验收。

原 Day41 压力回归[第一轮原始样本](../reports/day45/ci-round-1-load.json)100/200/500档受理7/10/19、429为93/190/481、各确认4单、释放3/6/15；[第二轮](../reports/day45/ci-round-2-load.json)受理5/10/17、429为95/190/483、各确认4、释放1/6/13；六档系统错误/未决0。旧库存500档两轮125 RESERVED/375不足，125唯一预占全部释放对账；重复释放请求500不当作500个订单。它们是既有配置回归，不替换 Day41，不代表默认8/128或生产容量。

本次日志36行匹配scheduled task error、177行匹配closed connection，匹配行数不是独立事故数，没有声称修复；四项中危、历史池超时/释放失败和其他旧边界继续保留。没有提前做JFR或连接池治理。

结项前正常fetch，无分叉，main仍为受测源；远端v0.2–v0.6对象与peeled目标逐一与Day43证据核对不变。结项只补本日文档及真实CI结果，backend/web/deploy/POM/.mvn/.github/scripts与受测源相同；独立结项文档CI另行跟踪，不预填通过、不为绿色结果循环提交。未改用户文件、调度时间或其他项目任务，不新增/移动标签。

Day45工程及必要验收完成。本轮不开始Day46；下次先核对结项独立CI和在途工作，若失败续Day45，确认完成后最早未完为Day46。本人复现与v0.1学习清单仍单列。

## 长期边界

只推进本日。历史 Day10/20 释放失败、Day40/41池超时、四项中危、旧调度/连接关闭告警、券EXPIRED、扫描公平性、全程读体截止、旧Outbox/Day23规范化与Redis未决安装停入场均保留，不能被绿色CI抹掉。本人学习复现/v0.1仍单列。不动用户.gitignore、面试知识库、旧手册/生成器或任何其他项目任务，不新增/移动工程标签。
