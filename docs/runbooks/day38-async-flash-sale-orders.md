# Day38 异步成单与结果查询

Trade 显式迁移到 V24，启用 `database,flash-sale-admission,inventory-saga,flash-sale-orders`，设置 `INVENTORY_RESERVATION_PILOT=true`。沿用已有 Trade 数据库、JWT、Redis 密码、`INVENTORY_ORIGIN` 和 `INVENTORY_COMMAND_TOKEN`。新活动成单要求远程库存模式，启动时继续检查 Trade 本地库存为空，禁止切换成双写；普通订单原有路径保留。应用启动不自动迁移或清库。

复用锁定 RocketMQ 客户端和已有 Broker。`MQ_NAMESRV_ADDR` 为必填 NameServer 地址，`FLASH_SALE_TOPIC` 默认 CommerceFlowFlashSale，生产者组默认 CommerceFlowFlashSalePublisher，消费者组默认 CommerceFlowFlashSaleOrders，`FLASH_SALE_BROKER` 和 `FLASH_SALE_QUEUE_ID` 指定唯一队列。须按既有 MQ 部署说明显式创建独立的一读一写队列 topic 和消费组，再启动应用。当前只接受一个队列、一个显式消费 owner，启动检查队列存在且 topic 仅有一个队列；未实现自动扩容、重平衡或多 owner 选举。与原订单通知 topic 分开配置。

先按 Day36 保存受理号，再按 Day37 完成 Lua 入场。随后买家调用下列接口，金额、SKU、买家身份及 epoch 均从既有持久记录读取。

| 接口 | 行为 |
|---|---|
| `POST /api/flash-sale-attempts/{uuid}/orders` | 请求体为字符串 receiver、address。读取原 Redis ADMITTED 后，在一个本地事务保存规范化收件信息、QUEUED 和专用 Outbox，202 返回原号及 resultUrl。 |
| `GET /api/flash-sale-attempts/{uuid}/result` | 仅本人读取 SQL 处理结果、订单号、订单状态和失败原因，不调用 Redis。 |
| `/flash-sale-attempts/{uuid}/result` | Vue 只读结果页，刷新仍查询原号，进入现有订单状态页查看或支付。 |

提交体示意如下，使用实际收件信息替换。

```json
{"receiver":"收件人","address":"收货地址"}
```

同号同收件信息重试返回现有 SQL 结果，不创建第二个事件；同号改变信息返回 409 / FLASH_SALE_SHIPPING_CONFLICT。QUEUED 之后重复提交依据持久检查点，不再依赖 Redis 账本可用性。当前 epoch 已变化仍拒绝新的提交，原号 GET 保持可查询。未入场返回 409 / FLASH_SALE_NOT_ADMITTED，Redis 未知为 503；未知时先 GET 原号，保留原收件内容再重试。字符串类型、长度、非空及额外字段由已有 JSON 约束和服务校验处理。未登录 401，角色不符 403，他人资源 404。

| 结果状态 | 含义 |
|---|---|
| PENDING_ADMISSION | 尚未形成持久成单请求。 |
| QUEUED | 成单请求与 Outbox 已提交，尚无对应订单。 |
| WAITING_INVENTORY | 已建 Trade 订单，库存或关闭确认仍在进行，不能据此判断可支付。 |
| ORDER_CREATED | 已完成库存预占确认的订单，继续读取 orderState，只有 PENDING_PAYMENT 时可支付。 |
| ORDER_FAILED | 库存预占失败或订单已关闭，不表示支付成功。 |
| REJECTED | 成单前业务检查拒绝，failureCode 指明活动额度、epoch、账号或商品原因。 |

Outbox 保存唯一 eventId、attemptId、epoch 和不可变 TEXT 信封，收件信息不进入消息。TEXT 配合 JSON_VALID 保留实际发送字节，避免本表 JSON 规范化改变已登记信封。原通知 Outbox 的历史规范化限制仍保留。工作器用数据库时间认领最多 10 条，30 秒租约及 token 围栏，事务外发送，只有 SEND_OK 才尝试标记 SENT。发送未知按原 eventId 退避重试，最大间隔 256 秒，不生成替代事件。应用的数据库租约不能取消已经在途的网络调用，重复发送由消费幂等兜底。

既有 trade_outbox 要求先有 order_id，且信封受订单事件契约限制。因此本次在订单产生之前使用专用成单请求表，网络传输继续复用 RocketMqTransport。

消费者验证消息 key、大小、版本、事件类型及数据库登记的完整信封字节，消息里的内容不能绕过持久受理状态。按买家、活动、受理、商品的顺序获取锁，活动 `allocated_quantity < total_quantity` 条件更新，创建订单与活动价快照、库存 Saga 命令、受理关联、Inbox 在同一 Trade 事务提交。每个受理只有一个事件和一个订单关联；重复事件不再次分配额度或追加库存命令。普通订单通知继续由原 Trade Outbox 产生，库存确认后才追加 ORDER_CREATED。

当前每次一件，活动价来自受理时快照，不接受客户端金额，不使用普通商品现价或券叠加；固定运费 1000 分，计算检查 long 溢出。消费时仍重新检查商品可售、账号、当前 epoch 和数据库活动额度。异步消费可在活动结束后处理已入场原号，活动窗口不被解释成必须在截止前完成远程事务。

网络调用不进入 Trade 事务。订单初始为 RESERVING，独立 Inventory 服务使用自己的数据库条件更新保护实物库存；回执未知时原状态保持，既有 Saga 按原命令查询再重发。已拒绝的库存命令使订单 RESERVATION_FAILED，结果为 ORDER_FAILED。活动 SQL 占用、Redis 令牌和买家资格此时保守保留，Day39 才增加确认后的幂等返还，不自动补满或重新开放资格。

消费位点只在业务事务提交后确认。处理失败时 seek 回原位点；seek 也失败则本 owner 停止继续轮询，需要先修复并重启 owner。当前异常消息可阻塞这一队列，未增加死信重放或跨队列调度。业务拒绝在完整回滚建单尝试后，另一个带同样身份和状态检查的事务记录 REJECTED 与 Inbox；若其他处理已完成，则返回既有结果。未知数据库错误保留原请求，不作为业务拒绝。

Lua 成功到 SQL 成单请求之间仍存在崩溃窗口。当前由客户端按原号查询、重试形成检查点；自动扫描恢复、令牌返还与 Redis 数据丢失重建按 Day39/40 继续。未验证整站容量、跨主机 HA 或端到端收敛时限，不把队列受理率当成最终成单率。

```powershell
. ./scripts/env.ps1
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=FlashSaleOrdersIT,FlashSaleAdmissionIT,MySqlMigrationIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
```

FlashSaleOrdersIT 复用既有隔离 Broker/MySQL 测试装置，另起真实 Redis、独立 Inventory 数据库及 Inventory JAR。原装置中的旧通知数据只用于迁移复核，新成单按本测试买家和活动核对。测试代理将真实 Inventory 成功响应丢弃，验证仍显示待确认并按原命令恢复；不使用 mock 或 H2 代替引擎验收。

测试手动派发工作器和库存命令，并提前设置测试命令到期，以稳定验证持久重试；不将测试恢复耗时作为生产端到端收敛承诺。
