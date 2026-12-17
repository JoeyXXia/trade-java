# Day29 服务边界与契约

2026-12-17。工程与必要验收完成。基线 cf4895a。核对项目总计划、56天每日计划、协作手册、Day1 约束、Day28 回归证据及库存、订单、支付、履约代码。适用目录未发现 AGENTS.md。Day28 结项 Actions 49759682558 与 v0.4 标签触发的 Actions 49759124632 均成功。远端 main 与本机一致，v0.4 仍指向 9ab8153。

|审查组|改动|
|---|---|
|本地库存接口|OrderInventory、LocalOrderInventory、InventoryReservations 和六个业务调用方。沿用原 Spring Bean 及事务传播|
|共享契约|contracts 内的 InventoryV1 和固定 JSON 样例测试|
|归属和迁移|服务边界说明、计划入口、运行说明与实际证据|

验收观察正常业务调用、事务外拒绝、JSON 大整数 ID 往返、兼容字段与非法版本，以及三方 schema/账号和切换责任。关键风险涉及绕过原事务代理、付款带锁读取的锁顺序，以及在远程切换时误用协议版本作为操作版本。

首轮定向构建启动后，复查发现 PaymentSettlement 仍直接锁预占表。在 Trade 测试编译阶段主动取消首轮，保留 initial-cancelled.txt，并把原查询迁入库存 Bean 和本地接口。后续定向包含 PaymentFlowIT。取消的快照无 Trade 验收结论。

第二轮的 5 个 JSON 测试通过后，检查既有单模块 Flyway 与定向命令时发现测试依赖也可能引入 reactor 构件解析。将测试归回 contracts，撤销 Trade 新增依赖，主动取消第二轮并保留 module-layout-cancelled.txt。最终构建用新布局验证，取消轮次不计入验收。

[服务边界、库存 v1 与迁移说明](../architecture/day29-service-boundaries.md)

最终定向命令为 `./mvnw.cmd -B -ntp -Pintegration '-Dit.test=OrderCreationIT,PaymentFlowIT,OrderClosureIT,RefundFlowIT,FulfillmentIT,ReturnFlowIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify`。Docker 实核为 Linux。定向文件为 targeted.txt，完整真实引擎回归沿用仓库的 GitHub Actions。

本机定向构建于北京时间 15:06:44 成功，耗时 5 分钟。Trade 共 38 项真实 MySQL 集成测试，创建 8、支付确认 6、关单 8、退款 5、发货 7、退货入库 4。普通测试共 12 项，contracts 5、Trade 5、支付模拟器 2。两类测试均为零失败、零错误、零跳过。新增用例证明 Spring 拒绝事务外预占，拒绝后库存、订单和预占明细无变化。运行时代码扫描确认库存实现、Store 和库存表引用均位于库存包内。

单模块命令 `./mvnw.cmd -B -ntp -pl backend/trade-service verify` 首次运行在 JVM 动态附加警告之后停止输出，主动取消并保留 `standalone-cancelled.txt`。以定向构建所用的权限重新运行，于北京时间 15:09:47 成功，耗时 14.839 秒，5 项普通测试均通过。实测 Trade 可以独立构建，契约测试留在 contracts。

## GitHub 验收

三组提交 21f3872、6e75822、ec2ff78 已推送到 `main`。GitHub API 确认源码 `ec2ff7823632b1a19c906b7221a0aa55a8faea0d` 对应 Actions 49998097877 第 1 次运行，于北京时间 15:32:47 成功。归档本段的后续文档提交有独立的 CI 记录。定向构建前记录的 14 个后端文件 blob 均与已推送的源码一致。 [GitHub Actions](https://github.com/JoeyXXia/trade-java/actions/runs/49998097877)

|检查|实测结果|
|---|---|
|checks 154117511215|Compose 配置、12 项后端普通测试、前端 9 文件 27 项测试、构建、npm audit high 门槛均通过，仍有 4 项中危|
|integration 154118227562，第 1 轮|真引擎集成 Trade 135 项、支付模拟器 8 项，另有 12 项普通测试，耗时 10:41|
|integration 154118227562，第 2 轮|同一批测试再次执行，耗时 09:51，两轮均为零失败、零错误、零跳过|

两轮均观察到事务外预占被拒绝，库存和订单事实无变化。库存 500 并发回归在本次托管运行器上每轮为 125 次预占、375 次库存不足，125 个唯一预占均释放并完成余额对账。该结果限于本次事务回归。 [本机证据](../reports/day29/local-verification.json) · [远程证明与日志索引](../reports/day29/github-actions.json)

Day29 交付本地库存接口、线协议契约与迁移方案。实际的库存独立服务、数据库权限反例、远程命令去重及有序补偿由后续 Day 验收。

历史容量与一致性边界沿用 Day28。截至 v0.4，本机 500 梯度有 359 次池超时，成功的 112 个唯一预占最终释放并对平。T03 为事务回归。券过期释放、扫描公平性、HTTP 全程截止、历史释放失败、消息历史映射及审计中危仍在既有报告中。学习 v0.1 和本人复现由学习者记录。
