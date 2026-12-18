# Day31 订单库存 Saga

Trade V19 增加库存命令 Outbox。Inventory V2 在预占头记录操作版本，并从 V1 已成功的结果恢复最高版本。新旧生产者和消费者应配对部署。数据库迁移和库存数据准备仍使用独立账号与显式步骤。

## 隔离环境启用

先按项目原有说明分别准备 Trade、库存和模拟支付数据库并迁移，库存使用 [初始化及显式 Flyway 迁移](day30-inventory.md)。执行 V2 前停止 V1 库存实例的写入，使版本回填使用稳定的结果账本。测试部署在同一主机回环地址，Inventory 只接收服务令牌。为目标库存库明确导入 SKU 库存快照，目录与价格仍由 Trade 校验。验证 Trade 库中没有现存的本地库存和本地预占，核对目标 SKU、实物数、预占明细与版本。切换前停止旧 Trade 写入实例以及库存导入写入方，避免同时有两个库存权威。

使用既有 Trade、支付环境变量，在 Trade 进程注入与库存进程相同的 `INVENTORY_COMMAND_TOKEN`。库存的数据库账号只提供给库存进程。启用远程订单库存所需的配置为 `INVENTORY_RESERVATION_PILOT=true`，库存回环地址默认 `http://127.0.0.1:8082`，可用 `INVENTORY_ORIGIN` 改端口。构建后在已配置的终端启动。

```powershell
./mvnw.cmd -B -ntp package
java -jar backend/trade-service/target/trade-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=database,payments,inventory-saga
```

本地表存在库存事实时，远程配置启动失败。远程订单一旦创建，同一 Trade 数据库继续使用远程配置；关掉开关会触发启动拒绝，避免恢复本地写入造成双写。远程配置下，原 Trade 库存管理写入口返回冲突。既有环境的库存批量迁移与在途订单接管需要单独演练。当前切换验证使用隔离数据和现有订单 HTTP API。默认配置继续使用原本地事务。

## 可查询的阶段

|阶段|Trade 可见状态|库存动作|
|---|---|---|
|提交订单|RESERVING|本地事务写订单、券、价格、幂等键和 RESERVE Outbox，提交后才发送|
|预占完成|PENDING_PAYMENT 或 RESERVATION_FAILED|成功才发布 ORDER_CREATED 并允许付款，库存明确拒绝时释放券|
|取消或预占超时|RESERVATION_CANCELING，确认后 CLOSED|更高版本的 RELEASE，未预占也保存取消墓碑|
|付款已受理|PAID|使用 Trade 中已确认的预占事实，库存不再次扣减|
|支付关单|CLOSING，远程释放确认后 CLOSED|由支付提供方裁决，确认关闭后再加入 RELEASE 命令|
|未发货退款|REQUESTED，远程释放确认后 SUCCEEDED|提供方已签名的退款结果与库存释放分开跟踪|
|发货及退货|发货先保持 PICKED，退货入库先保持 PENDING|SHIP 或 RETURN 确认后再提交对应本地终态|

未进入付款仲裁的库存订单可调用 `POST /api/orders/{id}/inventory-cancel`。超过 15 分钟仍为 RESERVING 的订单由扫描器发出同样的补偿。已有支付尝试时使用既有支付关闭仲裁。付款后发货与退款竞争仍以 Trade 订单锁裁决；发货待确认时暂停受理退款。订单详情、支付状态和履约时间线读取已提交的 Trade 状态。

## 恢复和对账

库存调用在 Trade 事务外。HTTP 未知时以同一命令 ID 查询库存，查无结果时重发同一载荷。Inventory 的库存、预占、审计流水和结果事件同事务，重复命令返回同一个结果。库存结果直接随内部 HTTP 响应或查询传回，Trade 在自己的事务中确认结果，正常订单通知仍由既有 MQ Outbox 发布。内部接口增加 `/ship` 和 `/return`，调用方获得对应的库存确认事件。租约用于短事务领取与结果确认，不能取消已送出的 HTTP。

使用独立的只读连接核对两侧事实。Trade 核对订单状态、券、库存命令的 `purpose/status/attempts/last_error/result_event_id` 及业务 Outbox；库存核对预占版本、余额、流水和原命令结果。Day28 SQL 适用于本地库存订单，远程订单使用上述分库核对。业务拒绝或持续未知时保留中间状态及证据，通过已有命令 ID 查询；禁止把失败直接写成成功、改事件 ID 或手工跳过补偿。库存管理远程接口、跨主机身份和批量迁移不在本次验收内。

```powershell
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=InventoryServiceIT,InventoryReservationSagaIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
```
