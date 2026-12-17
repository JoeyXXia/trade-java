# Day29 服务边界与库存契约

当前 Trade 的六条订单相关库存调用经过 `OrderInventory` 和 `LocalOrderInventory`。下单预占、付款确认的带锁读取、关单释放、退款释放、发货和退货都调用原 `InventoryReservations` Spring Bean。原 Bean 要求调用方已进入事务，付款确认仍在同一位置以订单号和买家号锁定预占行。商品可售校验、管理端库存查询和修改仍在 Trade 内运行。

|服务|数据归属|账号安排|
|---|---|---|
|Trade|身份、商品目录、价格快照、订单、券、支付退款本地状态、履约及 Trade 自身消息账本|现有 `commerceflow_trade`、`trade_app`、`trade_migrator`|
|Inventory|目标归属包括 `inventory_stock`、预占头和明细、库存流水及库存自身的消息和幂等账本|拟建 `commerceflow_inventory`、`inventory_app`、`inventory_migrator`，分别发放本 schema 的运行权限和迁移权限|
|Payment|外部支付意图、支付退款账本及请求 nonce|现有 `commerceflow_provider`、`provider_app`、`provider_migrator`|

Inventory 的账号和 schema 尚处设计阶段。迁移账号执行显式迁移，运行账号仅需所属库的 DML 权限，凭据分别配置。Payment 继续使用既有签名 HTTP 接口。Trade 的实体、SQL 和 Repository 归 Trade 工程，Inventory 拆出后在自己的工程内维护持久化。跨服务使用 DTO、API 或事件。库存 v1 DTO 与契约测试位于 `contracts`，Trade 的单模块迁移、测试仍通过既有工程配置执行。

|边界|现有版本或迁移目标|
|---|---|
|Trade HTTP|现有订单入口 `/api/orders` 沿用原路径及响应形状|
|Trade 消息|Outbox 信封 `schemaVersion=1`，`version` 为同一订单的事件序号|
|Payment HTTP|现有 `/api/provider/intents` 与 `/api/provider/refunds` 沿用原路径及签名协议|
|Payment 回执|签名 `PAYMENT_SUCCEEDED` 和 `REFUND_SUCCEEDED` 使用 `schemaVersion=1`，沿用现有校验，其中现有退款校验要求固定字段集|
|Inventory|新入口采用下述 v1 约定，库存操作版本独立于 Trade Outbox 事件序号|

## 库存 v1

|约定|形状|
|---|---|
|预占命令|拟议 `POST /internal/inventory/v1/reservations/{orderId}/reserve`，请求为 `Reserve`|
|释放命令|拟议 `POST /internal/inventory/v1/reservations/{orderId}/release`，请求为 `Release`|
|查询未知结果|拟议 `GET /internal/inventory/v1/reservations/{orderId}/commands/{commandId}`|
|异步结果|库存自己的消息通道使用 `Outcome`，事件类型为 `INVENTORY_RESERVED`、`INVENTORY_RELEASED` 或 `INVENTORY_REJECTED`|

`schemaVersion` 是 JSON 整数 1，控制载荷解码。正的有符号 64 位订单、买家和 SKU ID 以及 `operationVersion` 使用无前导零的十进制字符串。这样能保留 JavaScript 安全整数范围以上的值。`operationVersion` 由 Trade 对同一订单单调分配，控制新旧业务操作顺序。`commandId` 在同一次业务命令重试时复用。`eventId` 标识已持久化的消息，重发保留该 ID。`Outcome` 回传命令号、订单号和操作版本，带 UTC 时间与追踪 ID。拒绝结果携带稳定机器码。

预占接受 1–50 项互不重复的 SKU，数量为 1–999 的 JSON 整数。发布方可增加可选字段，同版本消费方忽略无关字段。已有字段的含义和 JSON 类型保持稳定，破坏性变更走新版本。入口的绑定应拒绝数字 ID、字符串数量、浮点数量、未知版本及未知事件类型。仓库用固定 JSON 样例和严格的测试绑定验证这一约定，生产解码器随入口实现。

上述路由和结果通道属于待接入契约。将来入口先验证可信 Trade 调用身份，再核对路径订单号与请求体，买家号只作为受信业务上下文。命令号相同且语义一致时返回保存的结果，命令号相同而语义改变时拒绝冲突。已持久接受和业务成功用明确的状态区分。客户端超时先查询原命令或以原 ID 重试。释放先到时需要记录墓碑或较新操作版本，迟到预占不得复活库存。命令去重、取消先到和消费重投需要随远程实现及 Saga 做真实测试。

## 迁移与切换

1. 在新库独立执行版本化迁移和 seed，为独立运行账号核对数据库授权。V6 当前引用 Trade 的 `catalog_sku` 和 `app_user`。目标库存库用自己的 SKU 引用数据校验商品，使用可信 Trade 上下文和逻辑 ID 记录买家及操作人。保留库存内部的主外键、边界约束、流水唯一键和订单预占幂等信息。
2. 在隔离环境备份并试导，保留预占 ID、状态、数量、版本、请求摘要和流水。分别在两个库取计数、活跃预占合计、库存余额和关键标识的比对结果。已关闭、退货和 V6 逻辑 ID 需要按原语义解释。Day28 SQL 可核对切换前 Trade 快照，切换后的跨库对账需要独立查询和证据。
3. 创建实际切换前清单，覆盖管理写、目录校验、六条订单调用、扫描和补偿入口。付款确认届时依赖 Trade 保存的已确认预占事实及有序状态转移，现有数据库行锁只适用于本地事务。完成独立部署、权限反例和迟到命令测试后才安排冻结写入、处理在途操作、导入最终快照并切换。每份库存只交给一个写入权威。
4. 切换前失败可继续使用原写入方。新库产生业务写入后，回退前先冻结写入、核对两边版本与结果并完成补偿或反向迁移。数据库备份、恢复和权限切换的实测属于迁移实施。

Day29 的可执行证据来自 v1 契约测试和现有事务的真实回归。库存独立进程、账号授权实施、远程命令和 Saga 各按后续计划验收。
