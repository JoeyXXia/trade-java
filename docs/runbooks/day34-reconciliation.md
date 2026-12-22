# Day34 跨服务核对与人工恢复

在启用 `database,payments,inventory-saga` 且按 Day31/Day32 配置远程库存的 Trade 实例显式执行 V21 迁移。继续使用原来的库存内部令牌和支付签名密钥。操作员使用已有管理员账号的 Bearer JWT。

`GET /api/admin/orders/{orderId}/reconciliation` 显示 Trade 订单状态、各库存命令的本地状态、版本、重试次数、最后错误和回执 ID。默认向 Inventory 查最高版本命令，使用 `?commandId=<uuid>` 查历史命令。存在 Trade 支付尝试时，通过既有签名协议查询提供方。支付成功回执校验签名、订单、意图、金额和币种。HTTP 查询在 Trade 数据库事务之外。三个时间戳分别标识读取阶段，不能据此断定跨库同一时刻的状态。无本地支付尝试时，提供方状态显示 `NOT_QUERIED`。

库存 `ACCEPTED` 表示该条命令已有接受回执。结合命令种类和较新版本判断当前状态。已接受的预占可能已被后续释放。 `ABSENT` 为服务返回未找到，`UNAVAILABLE` 为未取得结果，`MISMATCH` 为回执身份或内容校验不通过。远端读取不修改订单、库存和支付业务事实。提供方的正常签名认证仍写入其防重放 nonce 账本。

`POST /api/admin/orders/{orderId}/reconciliation/commands/{commandId}/retry` 返回 202 和 `SCHEDULED` 或 `ALREADY_DUE`。只处理该订单最新、已尝试且当前业务状态允许的待处理命令。活跃租约、旧版本、终态及已过期预占请求返回 409。操作事务只提前到期时间、清理已失效租约令牌并写入 `inventory_retry_audit`，保留业务 ID、载荷、版本、尝试次数和原始错误。到期后由正常调度接手，其第一步仍按原命令 ID 查询回执，找不到时再发原命令。重复点击对已到期行返回已有状态，调度已经执行并产生新退避后允许下一次审计操作。

| 等待或异常状态 | 操作 |
|---|---|
| `RESERVING` 或 `RESERVATION_CANCELING` | 等待原命令重试或按上述入口提前。已过期预占由已有扫描发取消命令，迟到预占受库存墓碑限制。 |
| `CLOSING` 且尚无库存 `CLOSE` | 由已有支付关单扫描核对提供方仲裁。确认 CLOSED 后才进入库存释放。提供方 PAID 时由原回调/关单核对确认。 |
| `CLOSING`、退款、发货或退货且已有待处理库存命令 | 查对应回执，满足条件时重试原命令。订单、退款及履约状态由业务确认路径推进。 |
| 终态库存拒绝、已确认回执不一致、支付签名或状态不一致 | 用命令和提供方意图标识留存证据，交人工复核。管理员入口不修改终态、不生成替代命令、也不发送支付或关闭请求。 |

提供方读取继承现有 HTTP 客户端的超时和响应体大小限制，尚无已验证的总读体截止。管理入口适用于单笔订单，跨库批量扫描和生产异地切换留待后续单独测量。

```powershell
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=InventoryReservationSagaIT,InventoryDiscoveryIT,InventoryServiceIT,OrderClosureIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
```
