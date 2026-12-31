# 第六周：秒杀正确性与恢复依据

本复盘以 Day41 结项 `5dab80aa5d0fbcaa31e17c3d6c8a37486b19d185` 的实际代码为依据。Day42 整理并复跑已有反例，不改变业务代码、迁移、部署或工作流；候选 CI 新发现 ws 高危后，仅补前端开发依赖锁文件的同主版本补丁，见当日进度。学习者本人复现与工程验收分开记录。

## 四种资源，四种证据

| 资源 | 事实与约束 | 不能替代的证据 |
|---|---|---|
| 买家资格 | MySQL `purchase_attempt.qualification_held`、生成列唯一键限制同活动有效买家 | Redis buyer 绑定不能替代数据库资格 |
| 入场令牌 | Redis 同槽 control 与 epoch ledger，按 attempt 保存决定 | ADMITTED 不证明已建订单或有实物库存 |
| 活动成单额度 | MySQL `allocated_quantity` 条件更新；attempt `allocation_held` 标识本号占用 | Redis remaining 不替代 SQL 最终额度 |
| 实物库存 | 独立 Inventory 的预占、流水、原命令回执 | ORDER_SUBMITTED 只证明 Trade 成单事务；需库存确认后才能待支付 |

入口 202 表示有持久受理号；checkout 的 PREPARED 表示地址已保存。结果查询把 ORDER_SUBMITTED 结合真实订单状态投影为 WAITING_INVENTORY、ORDER_CREATED 或 ORDER_FAILED；释放状态仍单独呈现。API 成功、MQ 位点、订单状态各自说明不同事实。

## Lua 状态与操作表

源码：[admission.lua](../../backend/trade-service/src/main/resources/flashsale/admission.lua)、[rebuild.lua](../../backend/trade-service/src/main/resources/flashsale/rebuild.lua)。显式两键共享 `{activityId}`，无 TTL；旧 epoch 先受 control 围栏约束。原结果中的 remaining 是该次决定的快照，不能当作当前余额。

| 操作与前置状态 | 返回/变化 | 重放与未知处理 |
|---|---|---|
| INIT，两键均不存在 | 写固定活动配置、epoch 和初始额度，READY | SQL 初始化认领先提交；之后只 STATUS，不能因超时再 INIT |
| STATUS，两键与配置完整 | READY，读当前余额 | 缺键、类型/TTL/配置异常为 UNAVAILABLE，不能补满 |
| LOOKUP，原号已有结果且买家一致 | 返回保存的决定与当时余额 | 不扣减；未知号 PENDING，身份不符 IDENTITY_CONFLICT |
| ADMIT，原号已有结果 | 返回原决定 | 仍先验证 epoch/完整性及 gate；暂停时不承诺成功重放 |
| ADMIT，新号、Redis TIME 早于开始 | NOT_STARTED，不登记终局 | 时间窗口为 `[starts, ends)`，以后可按原号重试 |
| ADMIT，新号、结束/已绑定买家/余额零 | ENDED / LIMIT / SOLD_OUT，保存结果 | 不扣减；以后原号仍返回该决定 |
| ADMIT，新号且条件满足 | ADMITTED；同一次 HSET 扣一、绑定 buyer、保存决定 | Lua 回复丢失后先原号 LOOKUP；不生成新号猜测 |
| RELEASE，原 ADMITTED 且绑定一致 | RETURNED；同一次 HSET 加一、清绑定、存墓碑 | 已 RETURNED/CANCELED 再调用返回墓碑，不重复加 |
| RELEASE，原失败决定或无原决定 | CANCELED，不加余额 | 校验没有本号的有效 buyer 绑定；迟到 ADMIT 不复活 |
| 任意旧 epoch 的 ADMIT/LOOKUP/RELEASE | EPOCH_CHANGED | 不写旧账本；即使旧 ledger 已丢也检查新 control |
| INSTALL，持久新计划的第一次派发 | 新 control 先切新 epoch 且 PAUSED，再安装对账余额 | SQL 的 first 只允许一次派发；重复请求 CHECK |
| CHECK / OPEN，同一已安装计划 | 验 epoch、配置、initial；OPEN 打开 Redis gate | missing ledger 仍停；OPEN 重试不重新安装、不重设 remaining |

Lua 脚本提供本次 Redis 执行的串行化，不能当作跨 MySQL/MQ/Inventory 的提交协议。INIT/INSTALL 包含多次 Redis 写命令，不能把脚本报错称为自动回滚；实现以缺键、不一致或 PAUSED 保守拒绝后续入场。Redis 的执行与回滚区别可参阅 [Redis 官方说明](https://redis.io/blog/you-dont-need-transaction-rollbacks-in-redis/)。单主全槽 Cluster 实验只证明同槽 EVAL 与 CROSSSLOT 反例，多主路由和故障转移未验。

## SQL 工作流与租约

| attempt 状态 | 已持久化的事实 | 后续工作 |
|---|---|---|
| PENDING_ADMISSION | 原号、买家、活动、epoch；持有资格 | 旧无地址意图只查询，不伪造地址；到期封存 |
| PREPARED | 加上规范化、同号不可变的地址 | LOOKUP；无决定才 ADMIT；成功后补 Outbox |
| QUEUED | attempt 与专用 Outbox 同事务提交 | 原 eventId 派发；消费者提交前不推进位点 |
| ORDER_SUBMITTED | SQL 活动额度、订单、库存 Saga 命令、关联与 Inbox 同事务 | 等独立库存确认；付款后保持资格 |
| REJECTED | 明确业务拒绝原因，资格仍持有 | 封存后按原号释放；不凭拒绝码猜远程无库存 |
| RELEASING | 封存，迟到 MQ 不得建单 | 已有订单先确认 CLOSED、无付款及原释放回执；再 Redis RELEASE |
| RELEASED | RETURNED/CANCELED，或新 epoch 对账后的 EPOCH_RETIRED | SQL 同事务释放资格与本号 allocation；旧号可查但不复活 |

V22–V26 必须显式迁移。数据库 CHECK、唯一键和业务条件一起约束模型，不能只任意更新 state。恢复 claim 使用数据库时间、30 秒租约和 token；短 SQL 检查点才有确认权，网络调用在事务外。默认每秒最多顺序认领 20 个，常规等待 30 秒、错误退避最高 60 秒；这些是配置与算法参数，不是端到端恢复承诺。旧 token 不得覆盖新 owner，但租约过期不能撤回已发到远端的请求。

## 原号恢复时序

```mermaid
sequenceDiagram
    participant U as 买家
    participant T as Trade / MySQL
    participant R as Redis
    participant W as 恢复器 / MQ worker
    participant I as Inventory
    U->>T: 创建原 attempt / checkout 地址
    T-->>U: 202 + 原号，PENDING / PREPARED
    W->>R: LOOKUP 原号，无决定才 ADMIT
    R-->>W: ADMITTED 或结果未知
    Note over T,R: Lua 提交后进程可能退出；SQL PREPARED 仍在
    W->>R: 恢复时 LOOKUP 同号
    R-->>W: 保存的 ADMITTED
    W->>T: 原号 QUEUED + 唯一 Outbox 同事务
    W->>T: MQ 消费：额度 + 订单 + 命令 + Inbox 同事务
    T->>I: 事务外原命令查询 / 预占
    I-->>T: 原回执；未知继续 RESERVING
    T->>T: 回执匹配后 PENDING_PAYMENT
    U->>T: 查询本人原号结果
```

## 故障窗口与恢复依据

测试方法所在目录为 [infrastructure](../../backend/trade-service/src/test/java/dev/commerceflow/trade/infrastructure)。表中类名省略共同的 FlashSale 前缀与 IT 后缀。表中是代码与既有反例的对应关系，不表示每个方法都在 Day42 本机重新运行；本日实际集合见 [运行说明](../runbooks/day42-review.md)和[验收摘录](../reports/day42/local-verification.txt)。

| 中断/竞争窗口 | 可相信的依据与动作 | 对应反例方法（类名省略 IT 后缀仅为阅读） |
|---|---|---|
| 初始化 SQL 认领后尚未 INIT | 已认领不证明 Redis 已执行；只 STATUS，缺失停入场 | Admission.sqlClaimWithoutRedisInitializationRemainsPaused |
| INIT 已执行、回复丢失 | 查询已有 ledger；丢失不能重新初始化满额 | Admission.lostInitializationReplyDoesNotRefillAndMissingLedgerFailsClosed |
| ADMIT 已执行、调用方未知 | 原 attempt LOOKUP 读取保存结果 | Admission.unknownReplyIsQueriedByTheSameDurableAttemptWithoutAnotherDebit |
| Lua 后进程强杀，SQL 未 enqueue | PREPARED 地址与原号仍在，恢复原决定后补唯一事件 | Recovery.aRealTradeProcessKilledAfterLuaCommitRecoversTheSameDurableCheckout |
| enqueue / 消费 SQL 写入失败 | 本地同事务回滚；原号重试或 seek 原位点 | Orders.attemptAndOutboxRollBackTogetherAndRetryKeepsTheOriginalNumber；consumerRollbackRewindsTheRealQueueAndDoesNotLeaveAnOrderOrQuota |
| MQ 发送成功但 SENT 未确认/消费提交后 ACK 未确认 | 原 eventId + 登记信封 + Inbox 与业务同事务；重投不再成单 | Orders.queuedRequestCreatesOneOrderFromRealRepeatedMessagesAtTheActivityPrice |
| Redis 许可多于 SQL 活动额度 | 消费时 SQL 条件额度检查，拒绝多余订单 | Orders.databaseQuotaRejectsAnExtraAdmittedIntentWithoutCreatingAnotherOrder |
| 活动允许但实物不足/库存回复丢失 | 不能待支付；原库存命令查询，确认后推进 | Orders.actualInventoryShortageNeverBecomesAnOrderReadyForPayment；lostRemoteInventoryReplyStaysPendingUntilTheOriginalCommandIsConfirmed |
| 支付关闭或库存释放未知 | 保持资格/allocation；需要提供方关闭及原库存 APPLIED 释放回执 | Recovery.providerAndInventoryUnknownsDoNotReleaseUntilBothClosingAndReleaseAreConfirmed |
| SQL 已封存、迟到 Reserve 或 MQ | Inventory 版本/取消墓碑拒绝复活；MQ 对封存号只记 Inbox | Recovery.cancellationTombstoneFencesTheStillPendingOriginalReserve；aLateRealMqDeliveryCannotResurrectAnExpiredQueuedIntent |
| RELEASE 执行后回复丢失 | SQL 仍 held；原号查/重放 RELEASE，确认墓碑才 finish | Recovery.aLostReleaseReplyKeepsSqlQualificationUntilTheOriginalReturnIsConfirmed |
| Redis 已返回令牌、SQL finish 失败 | 重试得到原 RETURNED；SQL allocation 与资格一次释放 | Recovery.sqlFinalizationFailureDoesNotDoubleReturnTheTokenOrDatabaseAllocation |
| 旧恢复租约继续执行 | SQL token/期限拒绝旧 owner 的检查点；不宣称取消远程调用 | Recovery.expiredRecoveryLeaseCannotCheckpointOrFinalizeOverANewOwner |
| Redis FLUSHDB | SQL PAUSED；核所有历史 held 与 allocated，付款保留，未付订单需释放证据 | Recovery.rebuildAfterActualRedisFlushPreservesPaidAllocationAndFencesOldMqAndCommands |
| 对账存在未决订单/库存/额度不符 | 整活动保持暂停，不生成可入场的新余额 | Recovery.unresolvedOrderAndUnknownInventoryKeepRebuildPausedUntilOriginalReleaseReceipt；rebuildRequiresAdminPauseAndConsistentSqlAllocation |
| INSTALLING 提交后尚未派发或回复未知 | 重试只 CHECK；无法证明未执行时保守暂停 | Recovery.lostInstallReplyCanOnlyQueryTheOriginalPlanAndNeverReinstall；aMissingInstalledLedgerIsNeverAutomaticallyReinitialized |
| Redis 安装后 SQL installed 失败 | 新 Redis gate PAUSED，重试确认同计划后提交 SQL | Recovery.sqlCommitFailureAfterRedisInstallRetainsPauseAndResumesWithoutRefilling |
| Redis OPEN 后回复丢失/SQL resume 未完成 | SQL 仍停新写入；原计划 CHECK/OPEN 确认再 resume | Recovery.lostOpenReplyLeavesSqlPausedUntilTheSameInstalledEpochIsConfirmed |
| 并发重建/旧 epoch 命令 | 一个持久计划首次 INSTALL；control 围栏、旧号退休 | Recovery.concurrentRebuildersDispatchOnlyOneInstallForTheDurableSnapshot；AdmissionCluster.realClusterAcceptsSameSlotScriptAndRejectsCrossSlotKeys |

新 epoch 顺序是 SQL PAUSED → 对账并封存、提交 INSTALLING → 首次 INSTALL → SQL 退休旧号并 INSTALLED → Redis OPEN → SQL OPEN。新余额为 total 减已付款保留数，绝非重置满额。付款后退款不自动开放本活动资格。INSTALLING 但缺 ledger、安装未知后再丢 Redis 的自动放弃/覆盖接口仍不存在，离线处置未验。对账一次锁活动及历史意图/相关订单，未测大规模锁预算。

## 为什么分布式锁不够

锁到期不能判断 Redis 是否扣过、MQ 是否落盘、Inventory 是否提交，也不能撤回已到远端的旧请求。如果超时后重新生成号，即便抢到了同一把锁，仍可能重复扣减。当前实现用原号结果与墓碑回答“做过什么”，用 SQL 本地事务和唯一约束回答“哪些事实一起提交”，用 token/epoch/库存操作版本限制“谁还能确认或写入”。这几种依据承担不同责任，不能互相替代。尚未验证的永久依赖故障、HA 或调度公平性不能靠锁的名称补成保证。

面试可按三分钟解释：先说明四种资源；用 Lua 已扣而进程强杀讲原号恢复；用 RELEASE 回复丢失讲未知保持资格；用 FLUSHDB 后付款额度保留讲新 epoch；最后给出真实请求分母和当前限制。学习者应亲自复跑并记录自己的观察，不能把自动化结果说成亲手操作。

## 实测口径与性能描述审查

Day42 未另设压测实验，不新增 QPS、吞吐或 SLA；完整 CI 会照常重跑既有负载类，结果单独归档，不替换下表 Day41 数据。Day41 原 JSON 保留完整延迟样本与环境：[本机](../reports/day41/local/measurements.json)、[CI1](../reports/day41/ci-round-1/measurements.json)、[CI2](../reports/day41/ci-round-2/measurements.json)。完整表格分别在相同目录的 load-report.md/html。

| Day41 数据集 | 100/200/500 初次受理 | 各档库存确认订单 | 对应预期 429 | 未成单释放 | 系统错误/未决 |
|---|---|---|---|---|---|
| 本机最终 | 4 / 4 / 4 | 4 / 4 / 4 | 96 / 196 / 496 | 0 / 0 / 0 | 均 0 |
| 源码 CI 第1轮 | 10 / 10 / 18 | 4 / 4 / 4 | 90 / 190 / 482 | 6 / 6 / 14 | 均 0 |
| 源码 CI 第2轮 | 6 / 8 / 16 | 4 / 4 / 4 | 94 / 192 / 484 | 2 / 4 / 12 | 均 0 |

全请求成单率各为 4% / 2% / 0.8%；受理后成单率必须另用 accepted 作分母。配置仅入口 4、积压 24、额度/实物 4、扫描 50ms；预置不同买家与真实令牌，测量保留 JWT/账号 SQL，不测登录/付款。总观察耗时包含串行 checkout 和自然后台推进，不是请求 P95 或生产 SLA。默认 8/128、稳态多活动、多节点和登录/付款容量未验。

审查范围为 README、第六周运行说明、当周原始报告和本复盘。没有找到需删除的已发布数字型 QPS/生产 SLA 结论；不能为满足“删除”而伪造历史错误或改写既有实测失败。总计划中的未来目标继续标为目标。Day37/38/40 运行说明的历史阶段描述保留，通过本复盘说明后续衔接，不把当时未测改成当时已测。

Day41 早期生命周期失败和 500 档 36 次连接异常保留；源码 CI 旧库存路径首轮 32 次池超时、历史 Day40 167/386 次及 200 档 36 次、Day10/20 释放失败不被绿色 CI 消除。中危依赖、券 EXPIRED、原 Outbox/Day23 规范化、扫描公平性、全程读体截止、旧调度清理告警、跨主机 HA 及大数据对账锁预算继续列为限制。v0.6 是工程证据里程碑，不能称作生产可靠性认证。
