# Day38 异步成单

2026-12-25 下午（北京时间）。Day37 结项 CI 51703077450 已核对 success，起点 f5b9f3c 与远程 main 一致。本轮仅推进 Day38，用户手册、生成脚本和 .gitignore 已有变更保留。

当前 MySQL 先留唯一受理号，Redis Lua 保存入场结果，数据库仍为 PENDING_ADMISSION。最小方案为显式 V24 扩展状态和专用 Outbox/Inbox，原号保存收件快照并排队，复用 RocketMqTransport 消费后创建 Trade 订单，再交既有远程库存 Saga 确认。活动占用额度由 MySQL 条件更新独立防超发，入场价格来自持久受理快照。

| 审查组 | 主要文件 |
|---|---|
| 持久提交 | V24、FlashSaleOrders、FlashSaleOrderController |
| 异步与最终约束 | FlashSaleOrderFactory、FlashSaleOrderInbox、FlashSaleOrderWorker、profile 配置 |
| 查询与验收 | Vue 结果页、路由、真实 MySQL/Redis/MQ/Inventory 测试、运行说明和报告 |

五项条件为受理排队先无订单、真实重复消息单次成单、数据库活动额度不超发、真实库存不足不能变为可支付订单、他人不能读取结果。最可能失败的边界是 Lua 已成功而 SQL/Outbox 提交失败，以及 Inventory 回执未知时误报成功。

配置要求已启用远程库存模式，结果页在 RESERVING 等待确认时显示 WAITING_INVENTORY；数据库订单存在与最终可支付明确区分。资格及失败占用的回补、扫描恢复和新 epoch 重建继续按 Day39/40 实施。[运行说明](../runbooks/day38-async-flash-sale-orders.md)

## 本机验收

真实 MySQL、Redis、MQ 和独立 Inventory JAR 定向验收于 15:17:19 完成，用时 3:11。新增成单 7、原入场 8、迁移 6 共 21 项集成及 14 项普通测试通过，失败、错误、跳过均为 0。新增类用时 68.99 秒，该时长只用于记录这次测试，未作容量或性能比较。[命令与实际摘要](../reports/day38/local-verification.txt)

真实重复 Broker 消息只产生一笔订单、一个 Inbox 和一次远程预占，排队时尚无订单，RESERVING 时查询等待库存，确认后才为 PENDING_PAYMENT。活动价为 1200 分，商品普通价 2000 分，订单保存活动价快照。失败注入在排队后制造 Redis 已入场 2、数据库额度 1 的差异，最终只创建 1 单，另一受理被 SQL 拒绝；真实库存仅 1 件而活动额度 2 时，只有 1 单可支付，另一单为库存预占失败，活动占用保守保留 2。

Outbox 插入失败时受理状态及 Outbox 同时回滚，按原号重试成功。库存命令追加失败时订单、额度及 Inbox 均回滚，实际队列 seek 后重试成功。真实 Inventory 已提交而代理丢弃响应时，查询保持 WAITING_INVENTORY，随后确认同一命令，只有一次库存效果。权限、收件信息不可变、变更信封和旧 epoch 拒绝均通过。

Vue 10 文件 32 项测试及构建通过，新增 3 项覆盖排队到确认、未知查询清除旧结果、账号切换丢弃旧响应。构建用时 8.30 秒。[前端摘要](../reports/day38/frontend-verification.txt)

首次测试编译因 HTTP 类型通配导入歧义失败；第二轮新类因测试令牌不是既有 Inventory 要求的 64 位十六进制而产生 7 个上下文错误，原入场及迁移通过但整轮失败。修正明确导入和测试令牌后，保持原断言与校验完成上述通过轮次。[失败与限制](../reports/day38/failures-and-limits.txt)

## 远程验收

本机必要定向检查通过，等待本次源码远程两轮完整回归后结项。没有新增秒杀容量测量。历史库存池超时、释放失败、旧调度清理告警、4 个中危依赖项、券 EXPIRED 与原 Outbox 规范化边界继续保留，学习者本人复现独立记录。
