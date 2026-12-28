# Day39 预扣故障恢复与确认回补

在 Day38 的远程库存、Redis 入场和单队列 MQ 配置之上，显式迁移 Trade 到 V25，启用 `database,payments,inventory-saga,flash-sale-admission,flash-sale-orders,flash-sale-recovery`。继续设置 `INVENTORY_RESERVATION_PILOT=true`，Trade 本地库存必须为空。支付提供方连接与签名配置沿用既有 payments 配置。应用启动不自动迁移，不清库，不新增服务或框架。旧 `/admission` 与 `/orders` 接口保留。

## 可靠提交入口

先按 Day36 创建持久受理号，再由本人调用 `POST /api/flash-sale-attempts/{id}/checkout`，JSON 请求体为字符串 `receiver`、`address`。接口在 SQL 事务中先保存规范化收件信息和 PREPARED，再返回 202。此时尚未取得入场、订单或库存承诺。该入口只保存意图，不在请求事务中执行 Redis 或 HTTP。

同号同信息重试返回原 SQL 结果；改变已保存的收件信息返回 409。未登录 401、非买家 403、他人受理 404。只有受理本人能查询 `/result`，收件信息不进入 MQ 消息。结果页增加 PREPARED、RELEASING、RELEASED 展示，刷新仍依据原号读 SQL。

恢复任务对原号先 LOOKUP，PREPARED 且无决定才 ADMIT；读到 ADMITTED 后，以已保存信息原子追加唯一 Outbox 并转 QUEUED。Outbox、消费、活动最终额度和远程库存检查继续复用 Day38。无收件信息的旧受理只能查询既有入场结果，不能猜测地址建单；15 分钟到期后封存并确认返还。旧客户端仍可在到期前按原号提交 `/orders`。

## 状态与提交边界

| 持久状态 | 含义及后续 |
|---|---|
| PENDING_ADMISSION | 旧接口待入场意图，无收件信息；扫描查询，不自动补地址。 |
| PREPARED | 已保存地址，扫描按原号查询或入场，再补成单检查点。 |
| QUEUED | 等待既有 MQ 消费；意图超过 15 分钟仍未建单，先 SQL 封存再返还。 |
| ORDER_SUBMITTED | 已建订单，只有库存确认后才可支付；跟踪原订单关闭或支付事实。 |
| REJECTED | SQL 消费已确定拒绝且未建单，可以进入确认回补。 |
| RELEASING | SQL 已封存，禁止迟到消息建单；尚未完成 Redis 与 SQL 两侧确认。 |
| RELEASED | Redis 已确认 RETURNED 或 CANCELED，SQL 同事务释放资格和本次活动占用。 |

恢复认领使用数据库时间、`FOR UPDATE SKIP LOCKED`、30 秒租约及随机 token。短 SQL 提交按买家、活动、受理、订单锁序复核 token、期限、epoch。旧持有者不能补检查点或确认释放。Redis 与支付 HTTP 均在 SQL 事务之外执行；租约不能中止已在途的网络调用，安全性依靠原号幂等和先封存。

扫描默认独立线程每秒触发，每轮最多处理 20 个到期认领，顺序处理；常规等待 30 秒，错误按原号指数退避，最高 60 秒。可通过 `commerceflow.flash-sale.recovery-delay-ms` 调整扫描触发间隔。字段 `recovery_next_at`、`recovery_attempts`、`recovery_error` 保存实际待办，不以日志代替恢复状态。没有跨主机 HA 或扫描公平性的容量证明。

## 返还必须有证据

未建单的确定拒绝或过期意图，先提交 RELEASING，再调用同 epoch Lua RELEASE。若原决定为 ADMITTED，Lua 单条 HSET 同时增加剩余量一次、将买家绑定设为空字符串、保存 RETURNED 墓碑；从未扣减或原决定为失败时只保存 CANCELED，余额不增加。重复 RELEASE 返回原回执，迟到 ADMIT 读取墓碑，不重新扣减。旧回执不能清除后来新受理的买家绑定。同槽、无 TTL、配置校验继续沿用 Day37，不裸用 INCR。

已有订单不能仅凭“预占失败”返还。RESERVATION_FAILED 会追加原 Saga 的 CANCEL，取得 Inventory 释放/取消墓碑回执，Trade 确认为 CLOSED 后才进入回补。RESERVING 超过订单 15 分钟按原版本取消；迟到 RESERVE 由 Inventory 版本围栏拒绝。待支付订单超期走既有提供方关单仲裁；支付未知保持 CLOSING，库存未知保持等待，不释放令牌、活动占用或买家资格。

释放资格要求 Trade 已记录 CLOSED、无成功支付记录，以及 CANCEL/CLOSE 的 APPLIED 且带 INVENTORY_RELEASED 回执。这里读取本服务已经校验并持久的远程结果，不跨库 JOIN。已确认支付视为完成购买，仍占用活动额度和本次购买资格，不因后续退款自动重新开放秒杀资格。

Redis 返回确认后，SQL 同事务将 `allocation_held` 对应活动计数减一、清除 `qualification_held` 并保存 RELEASED、release_decision、released_at。V25 给 V24 已建单受理补记 allocation_held=true；此前没有返还，因此不能按当前订单展示状态推测已释放。原受理、事件、订单与失败证据保留。当前有效买家唯一键在资格释放提交后才让出，重新受理生成新 UUID。

Redis 已返还但 SQL 失败时，资格和 SQL 额度保守持有；重试原 RELEASE 取得原回执后，再尝试 SQL 确认，不重复加令牌。SQL 封存后的迟到真实 MQ 消息只记录 Inbox 并提交位点，不复活订单。

## 观察与故障处理

```sql
SELECT id,activity_id,buyer_id,state,order_id,qualification_held,allocation_held,
       recovery_next_at,recovery_until,recovery_attempts,recovery_error,
       release_decision,released_at
FROM purchase_attempt
WHERE qualification_held=TRUE AND recovery_next_at IS NOT NULL
ORDER BY recovery_next_at,id;
```

优先恢复原依赖并等待原号任务，必要时按 Day34 对账运行说明读取原库存命令回执及提供方事实。不要手工修改买家资格、活动余额、Redis remaining 或删除墓碑。Redis 数据缺失、配置破坏或 epoch 不符时保持持有并记录错误，不重建满额。停入场、核对持久占用和新 epoch 重建留 Day40。持续依赖故障、坏 MQ 消息或数据库不可用没有无条件终态时限，不能把本日受控恢复实验解释成生产全程 SLA。

## 真实验收复现

```powershell
. ./scripts/env.ps1
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=FlashSaleRecoveryIT,FlashSaleAdmissionClusterIT,MySqlMigrationIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
```

装置使用真实 MySQL、Redis、RocketMQ、独立 Inventory JAR 及真实支付模拟提供方 JAR。独立 Trade JAR 在真实 Redis 已执行 ADMIT、代理尚未交付回复时被强制终止；恢复者从原 SQL 意图查询原 Lua 决定并补唯一事件，再由真实 MQ 与库存确认。

其他实验包括 SQL 检查点失败、8 个并发扫描、返还回复丢失、Redis 已返还后 SQL 确认失败、真实提供方及库存 503、先取消后迟到预占、封存后迟到 MQ、过期租约和 Redis 数据缺失。测试提前修改本测试意图、订单、租约和命令的到期时间并手动派发，以检查状态与单次效果；不把测试耗时当作生产收敛时限。Cluster 是单主全槽测试，不证明多节点路由、HA、OOM 或持久化恢复。前端组件测试也不代替浏览器端到端验收。
