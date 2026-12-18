# Day31 预占 Saga 与订单流切换

工程与必要验收完成。订单主路径已在隔离环境启用远程库存。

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

源码 `0e5cdc2` 的首次本机全量 `./mvnw.cmd -B -ntp -Pintegration verify` 耗时 16:34，于北京时间 15:39:05 结束。Trade 143、支付模拟器 8、Inventory 8 项集成及普通 12 项断言均通过；日志保留 Saga 测试上下文在容器回收后触发调度、以及 JVM 退出阶段的 Surefire 清理警告。随后只修正 Saga 测试生命周期，关闭测试类的 Spring 上下文。

该次全量的 500 并发库存回归得到 113 次预占、27 次库存不足、360 次连接池超时。500 次释放包含重复请求；113 个唯一预占均已释放，余额对平。Day30 的 361 次超时及 Day10/20 的历史释放失败仍按各轮实测记录。 [修正前全量日志](../reports/day31/full-before-context-cleanup.txt)

新增测试类结束时主动关闭 Spring 测试上下文。修正后单独重跑 Saga 和本地订单创建共 16 项真实集成测试及 12 项普通测试，全部通过。北京时间 15:42:06 确认 Saga 的 Hikari 池在线程退出前关闭，随后本地订单测试继续执行，构建于 15:42:33 结束，耗时 2:14。 [清理定向日志](../reports/day31/context-cleanup-targeted.txt)

首个源码 `0e5cdc2` 的 Actions 50247550773 第 1 次运行两轮均成功，Maven 分别耗时 11:04 和 10:35。测试清理提交 `f8bceb0` 的 Actions 50250674359 第 1 次运行被 Maven Central 429 阻断，父 POM 解析失败，集成作业跳过。仓库连接器无重跑权限，随后通过已配置的 GitHub 凭据对同一提交执行一次正常重试，GitHub 返回 HTTP 201。 [首轮 CI 记录](../reports/day31/earlier-ci.json) · [429 原始日志](../reports/day31/github-job-154985012311-central429.txt)

本机在 `f8bceb0` 重新运行全量，于北京时间 16:00:21 成功，耗时 16:08。Trade 143、Inventory 8、支付模拟器 8 项集成及 12 项普通测试均零失败、零错误、零跳过。检查日志中未再次出现 Saga 容器回收后的调度调用和 Surefire 强制清理警告。24 个源码与验收文件指纹已逐一核对。最终本机 500 并发实测 112 次预占、29 次库存不足、359 次连接池超时，112 个唯一预占均释放并对账。 [最终本机全量](../reports/day31/full-integration.txt)

## GitHub 最终验收

源码 `f8bceb0f2b3af43aa5a0e11bffda59852d325043` 对应 Actions 50250674359 第 2 次运行，于北京时间 16:08:27 成功。checks 154986174823 的 Compose 校验、12 项普通测试、前端 9 文件 29 项测试、前端构建和 npm audit high 门槛均通过，仓库仍报告 4 项中危。 [GitHub Actions](https://github.com/JoeyXXia/trade-java/actions/runs/50250674359/attempts/2)

integration 154986832868 的两轮耗时 9:22 和 8:53。每轮 Trade 143、Inventory 8、支付模拟器 8 项集成与 12 项普通测试，均零失败、零错误、零跳过。每轮核对到 9 条 Day31 审计标记，包含取消先到、响应丢失与重查、本地提交回滚、付款和退款、关单以及发货退货。远程库存 500 并发事务回归每轮为 125 次预占和 375 次库存不足，125 个唯一预占均释放并对账。保留上述本机连接池失败及既有容量限制。 [远程结果及原始日志索引](../reports/day31/github-actions.json)

两轮远程回归验收上述源码快照，结项报告提交有独立 CI。实际切换验证以空本地库存的隔离部署为边界，日常默认配置保留原本地事务。已有库的批量迁移、跨主机服务发现和端到端延迟仍待后续实测。

[切换与恢复手册](../runbooks/day31-inventory-saga.md)
