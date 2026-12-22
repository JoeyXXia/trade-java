# Day33 库存故障治理

按 [Day32 运行说明](day32-discovery.md) 启动 Trade 与两套库存实例。在 Trade 的既有 `database,payments,inventory-saga,inventory-discovery` profiles 后添加 `inventory-resilience`，沿用 Nacos、库存令牌和显式迁移。已启用库存 Saga 的实例有独立的库存派发调度线程。无发现配置时，同一治理也可包住原回环传输。

| 设置 | 行为 |
|---|---|
| 调用截止 | 每次等待最多 2.5 秒，触发后尝试中断。Feign 连接 1 秒、读超时 2 秒仍有效。 |
| 隔离舱 | 每个 Trade 进程最多两个实际库存调用，无等待队列。调用线程退出才释放名额。 |
| 熔断 | 最近四次计入的调用至少两次失败时打开 5 秒，半开仅允许一次真实探测。客户端身份等普通 4xx 不计入；429、5xx 与传输超时计入。 |
| 查询重试 | 短暂 I/O 故障、截止超时、502/503/504 时，回执 GET 最多两次，中间间隔 100 毫秒。熔断、隔离满、普通 4xx 均不做快速重试。 |
| 写入恢复 | 每次派发最多一次 POST；后续派发先用原命令 ID 查回执，再按事实决定是否重发原库存动作。 |

查看 `inventory_saga_outbox` 的原命令 ID、`attempts`、`last_error`、`next_attempt_at`、`lease_until` 及回执。打开熔断时，行继续等待并记为 `INVENTORY_CIRCUIT_OPEN`。隔离满或超过调用截止分别记录 `INVENTORY_BULKHEAD_FULL` 和 `INVENTORY_CALL_DEADLINE`。订单预占未确认时继续显示预占中。是否转入待支付取决于原命令回执与 Trade 状态，订单取消仍通过 Day31 的原库存补偿路径。

一次派发最多等待两次 GET 和一次 POST 的远程调用预算，配置合计 7.6 秒，另有本地线程调度与事务时间。已有 30 秒租约负责确认权。调用超时后远端仍可能执行并提交，下一次需查账本。每实例熔断与隔离独立，生产跨主机、总业务收敛期限和集群容量需要另外量化。

```powershell
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=InventoryDiscoveryIT,InventoryServiceIT,InventoryReservationSagaIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
```

[Resilience4j 核心装饰器](https://resilience4j.readme.io/docs/getting-started) · [TimeLimiter 配置](https://resilience4j.readme.io/docs/timeout)
