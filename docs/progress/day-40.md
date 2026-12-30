# Day40 Redis 丢失与重建

2026-12-29（北京时间）。起点 `0cf92d294ae3aa034054c4f42f3d8aed933a96f4`。Day39 最终纯文档独立 CI [52254985249](https://github.com/JoeyXXia/trade-java/actions/runs/52254985249) 已核对 completed/success，远程 main 与起点一致。在途仅本轮 Day40；本次不提前 Day41，也不动用户手册、面试 PDF、生成脚本和 .gitignore 改动。

## 当前实现与最小方案

Day39 已具备原号恢复、SQL 封存和确认回补；Redis 丢失会保守持有资格、记录错误，不能安全重新初始化。Day40 用 V26 持久暂停及安装阶段、对账计划与审计；先校验原订单/回执再安装新 epoch，保留真实付款占用。复用原服务、依赖与六个 profile，不新增服务/框架。

| 独立审查组 | 文件及改动 |
|---|---|
| 持久暂停与计划 | V26、FlashSaleRebuildStore、受理/checkout/订单检查点与消费暂停保护 |
| Redis 围栏与管理入口 | rebuild.lua、admission.lua、FlashSaleRedis、FlashSaleRebuildController、初始化保护 |
| 验收与操作说明 | FlashSaleRecoveryIT、FlashSaleAdmissionClusterIT、Day40 运行手册及 reports/day40 |

五项可观察条件：丢失后不补满；未收敛订单阻止重建；重复请求不重置余额；旧 epoch 命令和消息不建单或多返；已付款占用保留、已确认关闭释放可退役。最高风险是旧请求已在途、Redis 安装与 SQL 确认交错、未知安装后再次丢失。

## 实现与提交边界

管理员先独立提交 PAUSED。对账检查所有历史 epoch 的 allocation_held 与活动 SQL 占用一致；真实付款继续保留资格和占用。未付款订单必须 CLOSED 且有原库存取消/关闭的已应用释放回执，否则保持暂停；无订单意图可封存。只有快照确定后才提交 INSTALLING 和新目标 epoch/余额，并清除候选恢复租约。

网络在事务外：安装同槽新 Redis ledger（PAUSED gate）→确认后 SQL 原子退役并切 epoch（INSTALLED）→只开 Redis gate→确认后 SQL OPEN。原号 EPOCH_RETIRED 回执附目标 epoch，不伪造原 ledger 的返还。原付款订单/真实库存不修改，原 Outbox/Inbox 保留。旧 MQ 对 SQL 封存意图只记 Inbox，不复活。

INSTALL 认领一次，重复调用只 CHECK，OPEN 不写余额。安装回复丢失、SQL 提交失败、开门回复丢失都按原计划重试。认领后派发前崩溃或安装后再次丢失不能自动证明余额，保持暂停，离线处置边界见[运行说明](../runbooks/day40-redis-rebuild.md)。本日没有自动覆盖未决计划的接口。

## 逐步验证

真实 Docker 引擎已启动并访问；未安装软件。初次沙箱 Wrapper 不能写用户缓存，提升后发现缺少用户目录缓存、等待重复下载；停止本轮 Wrapper 等待，改用项目已有的同版本 `.tools/maven-user` 缓存，未换版本或下载源。

首轮相关回归用时 5:46，于 14:07:31 失败：43 项真实 IT 中 2 项断言失败、0 错误/跳过；14 项普通测试通过。清空 Redis 后旧 ledger 不存在，旧命令原先先返回 UNAVAILABLE；补上 ADMIT/RELEASE/LOOKUP 的控制 epoch 先行拒绝。SQL 故障注入走原项目 DEPENDENCY_UNAVAILABLE/503，测试原预期 500；修正断言契约，不改变全局异常映射。[首轮实测摘要](../reports/day40/initial-failure.txt)

第二轮于 19:35:36 结束，用时 5:32，43 项真实 IT 有 1 项失败、0 错误/跳过。恢复 21 项及 Cluster 重建均通过，原入场初始化接口回归发现 INIT/STATUS 在账本缺失时需要保留既有 503 契约。将先行 epoch 拒绝限定于 ADMIT/RELEASE/LOOKUP，旧 INIT 仍不可重建账本，不用宽松的状态集合掩盖语义变化。[第二轮失败摘要](../reports/day40/second-regression-failure.txt)

第三轮相关 44 项真实 IT（恢复 21、入场 8、成单 7、Cluster 1、迁移 7）及 14 项普通测试于 19:41:47 通过，失败/错误/跳过均为 0，用时 5:30。新增历史迁移用例把 V25 的 1 条 PREPARED 和 2 条原 RETURNED/CANCELED 回执升级至 V26，保留原初始化认领且不伪造退休记录。[第三轮摘要](../reports/day40/pre-paid-queue-pass.txt)

随后复查补上已付款旧受理的恢复队列/租约清理，避免新 epoch 后反复扫描已消费资格。最终代码上的恢复 21、Cluster 1、迁移 7 共 29 项真实 IT 及 14 项普通测试于 19:46:07 全部通过，失败/错误/跳过均为 0，用时 4:04，恢复类 127.1 秒。新断言先确认付款后待办仍存在，再验证新 epoch 保留付款占用且清除旧恢复待办；不把第三轮旧候选的成功当成补充代码已测。[最终本机命令和结果](../reports/day40/local-verification.txt)

真实专用 Redis FLUSHDB 后，活动额度 2 中已有 1 个真实付款，重建剩余为 1；迟到 MQ 没有创建旧订单，旧 ADMIT/RELEASE 被 epoch 拒绝，旧 INIT 缺失旧 ledger 时保持 UNAVAILABLE，均不返还或补满。未付款订单及真实提供方/库存 503 保持暂停，确认原关单及库存释放后才退役。安装回复丢失、安装后 SQL 失败、OPEN 回复丢失、四个并发管理员及二次丢失均保留原计划语义。单主全槽 Cluster 的新 Lua 重建余额为 0、旧 RELEASE 拒绝；没有多节点 HA 结论。

## GitHub 验收

三组真实提交 `d74b1d727446656c68e50939bb3f33599126fe88`（持久暂停/计划）、`388dd2dd0bea8300753443f8bbcd8fda7db67e50`（Redis 围栏/管理入口）、`404fdbabaa4b1187e447c6a8188d6888e62e2010`（验收/报告）已正常推送 main。Git 命令读取远程先遇旧代理不可达，临时去代理后曾成功核对起点；晚上两次读取又被连接重置，含一次有限等待的 HTTP/1.1。已连接 GitHub 工具仍正常核对 main 为原起点，但 Git Data 写入返回 403 Resource not accessible by integration，未成功创建远程提交或更新 main。随后只读检查发现既有系统代理 127.0.0.1:7890 已监听，通过原配置重新读取 main 成功；未安装或启动代理软件、未修改系统或 Git 全局代理。最终使用本机正常 Git fetch、三次 commit、非强制 push 完成发布。

2026-12-30 核对受测源 `404fdba` 的 [CI 52514465095](https://github.com/JoeyXXia/trade-java/actions/runs/52514465095) attempt1 completed/success，updated_at 为 2026-12-29 20:29:48（北京时间）。检查 `162468064890`、集成 `162468810795` 均成功。两轮完整回归各 Trade192、Inventory8、Provider8 共 **208 项真实 IT 及 14 项普通测试**，逐类失败/错误/跳过均为 0，用时 19:03/17:29。恢复类 21 项两轮用时 94.69/90.90 秒；V25 历史迁移在两轮均通过。前端 10 文件 33 项、构建 5.98 秒及 high 审计门槛通过，仍有 4 个中危。[远程原始结果摘录与汇总](../reports/day40/ci-final-summary.txt)

旧库存 500 并发梯度首轮实际为 125 预占成功、208 库存不足、167 连接池超时；第二轮 92 成功、22 不足、386 连接池超时。两轮成功的 125/92 个唯一订单均释放、余额对账；第二轮 200 并发也有 36 个连接池超时。必须保留这些失败，不能因 CI 成功而声称容量达标，也不对波动原因作未测归因。本日没有秒杀容量或端到端 SLA 测量。

旧调度生命周期告警仍出现，原始日志 31 行匹配 scheduled task error、160 行匹配 closed connection；这是匹配行数，不是独立事故数，不声称已修复。v0.2–v0.5 远程标签对象和目标已逐个读取并与本地历史匹配，未移动或补签。

Day40 工程及必要验收已完成。结项只提交报告、结果和计划入口，应用运行代码、测试、前端、部署、POM 和 CI 与受测 `404fdba` 相同；结项提交独立 CI 与上述成功源分开记录。下一轮先核对结项 CI 和在途工作，再选 Day41；本轮不提前实现容量实验。学习者本人复现和 v0.1 单独保留。

## 保留边界

单活动对账一次遍历历史并持锁，未测大规模数据、锁等待预算、跨主机 HA、OOM/断电持久化、自动放弃未决计划或生产端到端 SLA。测试提前到期及手动派发不代表生产恢复时限；本日不做 Day41 容量测量。历史池超时/释放失败、旧调度清理告警、4 个中危、券 EXPIRED、扫描公平性、HTTP 全程读体时限及 Outbox/Day23 规范化限制继续保留。v0.2–v0.5 不移动，学习者本人复现和 v0.1 单独保留。
