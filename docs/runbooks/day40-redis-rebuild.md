# Day40 Redis 丢失与新 epoch 重建

沿用 Day39 的六个可选 profile、`INVENTORY_RESERVATION_PILOT=true`、真实 Redis/MQ、独立 Inventory 和支付提供方。Trade 显式迁移至 V26 后再启动全部写入者。不要混跑未识别 `admission_phase` 的旧版本应用；旧版本必须先停机。沿用 `scripts/migrate-day2.ps1` 的 info/migrate/validate，禁止启动自动迁移、clean 或重置生产数据。

## 管理入口与流程

两个 POST 均需 ADMIN 身份，无请求体：

1. `/api/admin/flash-sales/{id}/admission-rebuild/pause`：持久暂停该活动。重复调用不会覆盖正在安装的计划。新受理、ADMIT、checkout 和成单检查点拒绝；MQ 消费暂停重试，不把暂停作为业务拒绝提交。查询原 SQL 结果不受影响。
2. `/api/admin/flash-sales/{id}/admission-rebuild`：首次必须已暂停。完成 SQL 对账并生成唯一目标 epoch，事务提交后安装 Redis；确认后提交 SQL 退役及 epoch 切换，再确认 Redis 开门，最后恢复 SQL 入场。

返回 409 `FLASH_SALE_UNSETTLED_ATTEMPTS` 时，仍为 PAUSED。先用原订单/支付/库存 Saga 收敛；等待原先的支付关单仲裁及库存回执，不手工填 CLOSED 或 APPLIED。没有成功付款的现存订单必须 CLOSED，且有原 CANCEL/CLOSE 的 APPLIED、非空 result_event_id 与 INVENTORY_RELEASED 结果。RESERVATION_FAILED 也不能跳过取消墓碑。依赖未知时继续暂停。

对账核对活动 `allocated_quantity` 与**全部历史 epoch**的 `allocation_held` 数量。真实 `trade_payment` 记录的购买继续保留资格和 SQL 活动占用，退款也不重新开放资格。没有订单的未决意图可以被封存；有订单但未确定收敛时禁止整个重建。余额是 `total_quantity - 已付款保留占用数`，不是活动配置总量，也不是根据 Redis 的旧 remaining 猜测。

## 跨提交检查点

| SQL 阶段 | Redis/SQL 含义 | 重试行为 |
|---|---|---|
| PAUSED | 入场暂停；原订单可继续支付/关单/库存协调 | 尚未满足对账时 409，保留暂停 |
| INSTALLING | 原意图先封存 RELEASING、清除候选恢复租约；已提交不可变目标 epoch/余额 | 只有领取计划的第一次调用可发 INSTALL；其他调用只 CHECK |
| INSTALLED | Redis 已确认新 epoch；SQL 原子退役候选意图、重算占用并切 epoch，入场仍暂停 | 对同一 Redis 检查点 OPEN，不重新写余额 |
| OPEN | Redis 开门确认后 SQL 恢复入场 | 重复请求只查询原计划，不重建或补余额 |

Redis 的控制键与新 ledger 同 `{activityId}` 槽；INSTALL 首先将控制键切新 epoch 并设 PAUSED，随后设置已对账余额。中途失败不会开放入场。CHECK 校验 epoch、配置、无 TTL、目标计划和初始余额标记，OPEN 只改 gate，不重写 remaining。旧 epoch 的 ADMIT/RELEASE/INIT 在控制键切换后拒绝；旧 MQ 按原 SQL 登记信封查到 RELEASING/RELEASED 只确认 Inbox，不能建单。暂停前在途旧 ADMIT 可以在旧 Redis 留痕，但不能越过暂停的 SQL 成单检查点。

`EPOCH_RETIRED` 是“新 epoch 已接管、旧意图已封存”的 SQL 回执，保存 `retired_by_epoch`；它**不是旧 Redis 已经 RETURNED 的伪造凭证**。封存和重建成功后，未付款旧意图释放资格，可创建新受理号；已付款旧号保留购买资格和占用、清除恢复待办及旧租约，仍可本人查询 SQL 结果，重新提交入场会因旧 epoch 冲突而拒绝，不允许重复购买。

## 未知与二次丢失

503 `FLASH_SALE_REBUILD_PENDING`：只重试相同活动的重建入口并查看以下 SQL。INSTALL 回复丢失、Redis 已安装但 SQL 提交失败、OPEN 回复丢失都保留检查点；重复请求不补满。既有全局数据库异常也可能返回 503 `DEPENDENCY_UNAVAILABLE`，先查原阶段，不能推断安装未发生。

如果 INSTALLING 已提交但进程在派发 INSTALL 前退出，或者未知安装后目标 ledger 又丢失，自动路径无法区分“从未执行”和“执行后丢失”。本日选择保守暂停，**不自动二次 INSTALL**。恢复原 Redis 持久检查点后可再 CHECK；无法恢复时停止所有应用写入者及旧网络会话，备份 SQL/Redis 证据，交离线重新对账与新计划处置。本日没有自动放弃/覆盖未决计划的管理接口，不提供手工清字段解锁 SQL，也不把这种人工处置声明为已验收。应用重启本身不会改变一次性派发认领。

正常已经 OPEN 后再次丢 Redis，可先 pause，再创建新的目标 epoch；不会复用前次 epoch。此路径仍要求所有未付款订单先收敛。

## 只读观察

```sql
SELECT id,epoch,admission_phase,total_quantity,allocated_quantity,
       rebuild_previous_epoch,rebuild_epoch,rebuild_remaining,
       rebuild_started_at,rebuild_completed_at
FROM flash_sale_activity WHERE id = :activity;

SELECT id,epoch,state,order_id,qualification_held,allocation_held,
       release_decision,retired_by_epoch,recovery_error
FROM purchase_attempt WHERE activity_id = :activity ORDER BY id;

SELECT * FROM flash_sale_rebuild_audit
WHERE activity_id = :activity ORDER BY started_at,epoch;

SELECT SUM(allocation_held) AS held FROM purchase_attempt WHERE activity_id = :activity;
```

`:activity` 是客户端绑定参数示意，不要把未检查输入拼成 SQL。审计保存操作管理员、前后 epoch、初始余额、保留数、退役数及安装/完成时间，不含收件信息或令牌。

## 验收与限制

```powershell
. ./scripts/env.ps1
# 本机 Wrapper 缓存位于项目内；新环境按既有 Wrapper 引导说明准备。
$env:MAVEN_USER_HOME = Join-Path (Get-Location) '.tools/maven-user'
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=FlashSaleRecoveryIT,FlashSaleAdmissionClusterIT,MySqlMigrationIT,FlashSaleOrdersIT,FlashSaleAdmissionIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
```

只在 Testcontainers 专用 Redis 使用 FLUSHDB，不对开发/生产实例执行。新用例复用真实独立库存、支付 JAR 和 MQ，包含整库丢失、已付款占用、旧消息、旧命令、未知依赖、丢回复、SQL 失败、并发管理员、资格/退休 CHECK 负例。实际逐轮结果见 `docs/reports/day40`，测试名字或命令不等于通过。

重建持有单活动及相关意图/订单 SQL 锁并一次扫描活动历史，适用于当前教学数据；未测大型活动对账耗时、锁预算、跨主机 HA、多节点 Cluster 路由、Redis OOM/断电持久化恢复或全程 SLA。单主全槽 Cluster 只验 Lua 同槽与旧 epoch 拒绝。Day41 才做秒杀容量实验；历史池超时、释放失败、旧调度清理告警、中危依赖、扫描公平性、读体全程截止、券 EXPIRED、原 Outbox/Day23 规范化边界继续保留。
