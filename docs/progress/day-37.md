# Day37 Lua 入场控制

2026-12-25（北京时间）。Day36 结项 CI 51484069092 已核对成功。起点为 f9da9c1，远程 main 与本地一致，保留用户手册、生成脚本和 .gitignore 的已有变更。

当前已有 MySQL 活动、唯一有效买家受理号、价格与 epoch 快照，状态为 PENDING_ADMISSION。本日最小方案复用 Lettuce，增加可选 flash-sale-admission profile、显式 V23 初始化认领和同槽 Lua。先提交 MySQL 意图，再调用 Redis；Lua 结果独立查询，后续状态落库与异步成单按 Day38 推进。

| 审查组 | 涉及文件 |
|---|---|
| 初始化与脚本 | V23、AdmissionInitialization、flashsale/admission.lua、profile 配置 |
| 受理号接口 | FlashSaleRedis、FlashSaleAdmission、FlashSaleService 身份复用 |
| 验收与报告 | FlashSaleAdmissionIT、真实 Cluster 同槽验收、运行说明和 docs/reports/day37 |

五项可观察条件为并发不超发当前 epoch 额度、同号重试返回原决定、Redis 时间窗口生效、旧 epoch 与越权调用拒绝、响应丢失与数据缺失时不盲目补令牌。最高风险是脚本执行成功但响应丢失，以及初始化重复或数据丢失导致额度复活。

脚本结果表示 Redis 入场决定，MySQL 库存和活动最终额度校验留在成单阶段。SQL 初始化认领后发生崩溃可导致保守停入场，恢复新 epoch 由后续计划处理。[接口及运行说明](../runbooks/day37-lua-admission.md)

## 本机真实验收

定向验收于 09:06:11 完成，用时 2:31。新增 FlashSaleAdmissionIT 8、FlashSaleAdmissionClusterIT 1，原受理 8、迁移 6，共 23 项真实集成及 14 项普通测试通过，失败、错误、跳过均为 0。[命令与原始摘要](../reports/day37/local-verification.txt)

12 名买家为额度 3 的活动取得 3 个 ADMITTED、9 个 SOLD_OUT，剩余 0，重复返回原决定，数据库仍保留 12 条 PENDING_ADMISSION，未生成订单或交易 Outbox。同号 8 次并发只扣 1，其他买家继续消费后，原号仍返回当次剩余快照。TCP 代理在 Redis 已完整回复后切断连接，HTTP 为 503，原号 GET 找回 ADMITTED，重复 POST 未再扣令牌。

初始化回复丢失后可读取既有账本；删除本测试活动两键后，初始化、查询及入场均为 503，SQL 认领仍保持，额度未复活。认领已提交但 Redis 尚未初始化的崩溃边界也保持暂停。权限、持久原号、Redis 时间窗、买家绑定、错类型、无 TTL 和事务外调用均已验证。

单主拥有全部槽的真实 Cluster 模式接受同槽脚本，跨槽负例返回 CROSSSLOT，大于 2^53 的买家 ID 以字符串处理，旧 epoch 被拒。活动结束后，同配置的原号重试仍返回先前 ADMITTED，新号返回 ENDED。未验证多节点路由、拓扑变化或 HA，也未测量秒杀容量。

首次构建因测试通配导入导致 Container 歧义而失败，修正明确导入后通过；初始命令也纠正了迁移用例名称。失败没有记为集成成功。[失败与限制](../reports/day37/failures-and-limits.txt)

## 远程验收

源码 `9d79bce6daa904a707a697f8e4d8932a262d5d23` 的 [CI 51699098811](https://github.com/JoeyXXia/trade-java/actions/runs/51699098811) attempt1 于北京时间 09:36:00 成功。检查作业 159815897210，集成作业 159816412295。两轮完整回归各 Trade163、Inventory8、Provider8 项真实集成及普通 14 项通过，失败、错误、跳过均为 0，用时 13:39、12:57。新增 9 项在两轮均通过。前端 9 文件 29 项、构建和高危依赖门槛通过，4 个中危审计项保留。[CI 原始摘要](../reports/day37/ci-final-summary.txt)

既有库存 500 并发梯度两轮各 125 个预占成功、375 个库存不足，成功订单均释放对账。这些属于旧库存回归，本日没有新增秒杀容量测量。历史本机池超时、释放失败和旧测试调度清理告警继续保留，CI 成功不抹去其限制。Redis 故障注入覆盖已生成回复后的连接断开和本测试活动键删除，尚未验证 OOM、进程断电、复制故障转移或持久化恢复。

工程与本日必要验收完成。实现分为 `dc0c42b` 初始化及 Lua、`58ad2d3` 接口与真实验收、`9d79bce` 运行说明和本机报告。随后结项文档提交单独触发 CI，其状态与上述受测源码区分。历史 v0.2–v0.5 的本地和远程标签对象、目标均实核未变。下轮先核对在途工作，再按 Day38 推进明确状态迁移与异步成单。学习者本人复现清单独立记录。
