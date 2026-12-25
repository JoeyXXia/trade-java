# Day37 按受理号原子入场

Trade 显式迁移至 V23 后，启用 `database,flash-sale-admission`。沿用现有 Redis 镜像和 Lettuce，连接配置为 `REDIS_HOST`、`REDIS_PORT`、`REDIS_PASSWORD`，端口默认 16379。密码必填。沿用既有数据库和 JWT 配置，迁移仍由受控 CLI 执行，应用启动不自动迁移或清库。

先由管理员创建活动，买家调用 Day36 受理接口保存 MySQL 意图，再按下表操作。

| 接口 | 身份及结果 |
|---|---|
| `POST /api/admin/flash-sales/{id}/admission-initialization` | 管理员，200 / READY。第一次先提交 SQL 一次性认领再初始化 Redis，重复调用只读已有状态。 |
| `POST /api/flash-sale-attempts/{uuid}/admission` | 买家本人，202 返回独立入场决定及原受理号、epoch、当次剩余额度快照。 |
| `GET /api/flash-sale-attempts/{uuid}/admission` | 买家本人，200 查询 Redis 中原决定，无结果时为 PENDING，不执行预扣。 |

入场决定包括 ADMITTED、SOLD_OUT、ENDED、LIMIT。开始前返回 NOT_STARTED 且不保存终局决定，之后可按原号重试。相同受理号已有决定时返回原结果，包括原来的 remainingAtDecision；它不代表当前剩余额度。READY 的数值表示初始化状态查询时的剩余额度。PENDING 与 NOT_STARTED 的额度字段为 null。入场决定与 Day36 的持久 PENDING_ADMISSION 分开呈现，本阶段数据库状态保持原值，ADMITTED 只表示取得入场令牌。

未登录为 401、角色不符为 403、他人或不存在的受理号为 404。MySQL 或 Redis epoch 不匹配为 409。Redis 连接失败、超时、数据缺失、类型错误或配置异常返回 503 / FLASH_SALE_ADMISSION_UNKNOWN，并保留原号。客户端先查询原受理号，再在同一 epoch 按原号重试。应用不自动重发 Redis 命令，也不因未知结果增加额度。

`cf:flash:{activityId}:control` 保存固定 epoch、总量、起止微秒时间，`cf:flash:{activityId}:{epoch}:admission` 保存 remaining、buyer 绑定和 attempt 决定。所有显式脚本键使用同一个 hash tag，买家 ID 保持十进制字符串，避免 Lua 浮点转换损失大整数精度。脚本使用 Redis TIME 判断 `[start,end)`，时间源与 Day36 的数据库时钟不同，部署需要时钟同步，跨引擎时钟偏移尚未测量。

脚本先校验结构、epoch、配置及无 TTL，再读取原决定，最后判断时间、资格和额度。成功预扣用一条 HSET 同时保存额度、买家绑定和受理结果。脚本的原子执行范围只覆盖 Redis；数据库和消息提交由后续步骤分别处理。[Redis 脚本文档](https://redis.io/docs/latest/develop/programmability/eval-intro/)、[Cluster hash tag 规范](https://redis.io/docs/latest/operate/oss_and_stack/reference/cluster-spec/)

两个键和全部受理标记均不设置 TTL。生产入场账本需要专用容量与 noeviction 策略，不能把可丢弃缓存的清理规则套用到这里。当前应用逐次建立并关闭连接，连接和命令预算各 500ms，关闭自动重连与断线排队；这些配置不构成跨网络端到端收敛期限或吞吐承诺。

SQL 的 redis_initialization_started 一经认领保持 TRUE。认领提交后尚未发出 Redis 命令就崩溃，会保守停入场；Redis 执行初始化后丢响应，重试只查询现有账本。两键被删除、任一键缺失或损坏时，初始化接口也不能补满。此阶段保留原意图并暂停，后续按 Day40 的对账和新 epoch 重建计划恢复。不要手工清认领标志、改计数器、删标记或重置原 epoch。

```powershell
. ./scripts/env.ps1
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=FlashSaleAdmissionIT,FlashSaleAdmissionClusterIT,FlashSaleAttemptsIT,MySqlMigrationIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
```

验收使用锁定真实 MySQL、Redis 和单主拥有全部槽位的 Cluster 模式 Redis。TCP 代理只用于测试，在 Redis 完整回复产生后主动断开客户端，验证真实未知结果。Cluster 测试确认同槽 EVAL 和跨槽 CROSSSLOT 反例；多节点路由、拓扑变化、复制故障转移和 HA 尚未验收，当前生产客户端为直连 RedisClient。并发用例是正确性实验，尚未测量秒杀容量。

后续 Day38 增加明确的数据库状态迁移和 Outbox，成单时最终检查活动额度与实际库存；Day39 处理持久恢复和幂等返还；Day40 处理数据丢失后的对账重建。现有 MySQL 库存权威和远程库存 Saga 保持其原有责任。
