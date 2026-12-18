# Day31 预占 Saga 与订单流切换

2026-12-18。核对项目总计划、56 天计划、AI 协作手册、Day1 约束、Day29/30 实现与验收。基线 f2b33f3 的 Actions 50010953532 第 1 次运行成功。适用目录未发现 AGENTS.md。此前下单、付款确认、关单、退款和履约对本地库存操作有事务依赖。依据已确认的范围，在空本地库存的隔离环境通过现有订单接口切换到独立库存服务。

|审查组|最小改动|
|---|---|
|库存命令|共享契约、Inventory V2、版本校验、取消墓碑、发货和退货命令|
|订单接入|Trade V19 和库存 Outbox、远程响应确认、既有订单资金和履约入口及前端状态|
|验收与运行|独立进程与真实 MySQL 测试、故障原始记录、运行手册和计划入口|

可观察验收条件包括取消先到再补达预占时余额不变、相同命令重放可查询、远端成功而本地提交失败时可恢复、库存不足时释放券，以及真实切换后的付款、关单、退款和发货退货对账。最易失败的边界为远程确认与 Trade 提交之间丢包，旧版本预占晚于补偿到达，以及发货尚未确认时退款进入。

首轮库存侧定向成功，8 项 Inventory 集成测试和 5 项契约测试通过。首轮 Trade Saga 定向存在失败，注入用的 MySQL CHECK 不能引用自增主键，遗留先前待发命令也影响后续用例。将故障注入改到库存命令 Outbox 的结果提交点，仍覆盖远端先成功、本地结果和订单事件共同回滚的窗口。前端首次验证把说明文字也计为支付按钮，已调整断言范围。 [首轮 Saga 日志](../reports/day31/saga-initial-failure.txt) · [首轮前端日志](../reports/day31/web-initial-failure.txt)

补齐付款、关单、退款与履约后，第二轮定向通过。命令为 `./mvnw.cmd -B -ntp -Pintegration '-Dit.test=InventoryServiceIT,InventoryReservationSagaIT,OrderCreationIT,PaymentFlowIT,OrderClosureIT,RefundFlowIT,FulfillmentIT,ReturnFlowIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify`。Inventory 8、Trade 46 项集成及 12 项普通测试通过，零失败、零错误、零跳过。耗时 6:56，北京时间 15:17:03 完成。该轮先于最后的启动权威约束和过期扫描复验。 [扩展定向日志](../reports/day31/saga-targeted.txt)

前端 `npm test` 通过 9 个文件中的 29 项，用新测试查看预占中的订单、取消后的状态和付款按钮门槛。 `npm run build` 完成。 [前端日志](../reports/day31/web.txt)

最终快照使用 `./mvnw.cmd -B -ntp -Pintegration '-Dit.test=InventoryServiceIT,InventoryReservationSagaIT,OrderCreationIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify` 验收。Inventory 8、Trade 16（Saga 8、本地订单创建 8）项真实集成测试及普通 12 项均零失败、零错误、零跳过，耗时 2:48，北京时间 15:20:12 完成。过期扫描先发送取消，延迟的预占命令随后被拒绝。另有真实响应丢失和本地提交失败恢复的证据，以及付款确认、关单、未发货退款和已发货退货的验证。 [最终定向日志](../reports/day31/final-targeted.txt) · [源码指纹和结果](../reports/day31/local-verification.json)

[切换与恢复手册](../runbooks/day31-inventory-saga.md)
