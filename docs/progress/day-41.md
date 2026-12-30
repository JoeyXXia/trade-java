# Day41 秒杀压测与限流

2026-12-30（北京时间）。先核对 Day40 结项 [CI52650219344](https://github.com/JoeyXXia/trade-java/actions/runs/52650219344) completed/success，checks162933401447、integration162934003523 均成功；本地与远程 main 起点均为 `8a2d4d4584a4d4c02619dc4f47f0376095e4966d`。当前无其他在途开发，只做 Day41，不提前 Day42。用户 .gitignore、面试 PDF 目录、旧手册与生成脚本保留。

## 当前实现和最小修改

Day40 已提供持久暂停、对账重建和旧 epoch 隔离，但秒杀 POST 没有入口并发限制，也没有数据库未成单积压上限。Day41 沿用锁定依赖及 MySQL/Redis/MQ/Inventory/provider，增加进程内非等待写入闸门和单活动 SQL 背压，配套真实 100/200/500 客户端实验。结果以单独报告表格展示，买家流程不承载技术压测数据。

| 独立审查组 | 涉及文件 |
|---|---|
| 入口与持久背压 | FlashSaleLoadPolicy、FlashSaleEntryFilter、FlashSaleLoadErrors、SecurityConfiguration、FlashSaleService、admission 配置 |
| 测量与边界验收 | FlashSaleLoadIT、原 Lua 测试显式入口配置、汇总脚本、保留测量的 CI artifact/预算 |
| 实测与进度 | 原始 JSON、Markdown/HTML 结果、运行说明、失败记录与计划入口 |

五项可观察条件：过载 429 与系统错误分开；积压不超过配置上限；同号重试不多占；最终库存、活动额度和资格对应；受理率、成单率与未决数均有原始计数和分母。最可能失败的是入口仍让账号 SQL 竞争、计数新增并发越界，以及把等待中的原号算成确定失败。

## 已实现

JWT 验签后、账号查询前的 `Semaphore.tryAcquire` 控制指定 POST 同时执行数，无许可不等待，返回 Retry-After。拿到许可仍进行当前账号、角色及资源授权，finally 归还。SQL 受理使用活动行排他锁和 READ_COMMITTED，把原号查询、未成单持有资格计数及新增串起来。满额返回另一类 429；database 模型也执行积压限制，避免其他配置组合绕过同一写入口。查询与管理员恢复入口继续可用。

默认并发 8、积压 128；本次受控实验并发 4、积压 24、活动/远程库存 4，三档顺序新建活动/SKU，真实定时工作者 50ms 扫描。用户和令牌在负载前准备，测量保留真实 JWT/账号 SQL，不测登录和付款。202 不是成单；只把库存确认的 PENDING_PAYMENT 计订单。全量与已受理 P95 分列，未决和错误独立记录。[运行说明和统计口径](../runbooks/day41-flash-sale-load.md)

## 逐步验证

启动已安装 Docker Desktop，未安装软件。主代码初次构建于 15:00:19 成功，用时 40.281 秒。首轮测试编译因 JDK/Spring 同名 HttpRequest/HttpHeaders 导入歧义失败，23.308 秒、15:05:18，未开始压测；改明确导入，日志保留。

第二轮中三档实测受理为 4/4/7、各确认 4 个真实库存订单，预期拒绝 96/196/493，系统错误/未决均 0；积压、账号、许可归还和 SQL 故障边界断言也通过。但 afterAll 直接关闭上下文导致 Spring afterTestClass 事件报错，**整套验收不算通过**。保留 [初测 JSON](../reports/day41/initial-measurements.json)，不当作最终受测源码。修正为先停止本测试工作者、保留 Spring 上下文由 DirtiesContext 正常关闭，再清理本测试依赖。最终代码复验仍待完成，未提交/推送 Day41。

第三轮于 15:21:13 结束，用时 4:21；20 项报告为 1 失败、0 错误/跳过，14 普通检查通过，原受理和 Lua 套件各 8 项通过，afterAll 清理错误已消失。但 500 档出现 36 次 ConnectException，没有 HTTP 状态；该档另有 6 个 202、458 个预期 429，最终 4 单、2 次未成单释放、0 未决。零系统错误断言保持失败，不把连接未知并入预期拒绝。[失败测量](../reports/day41/transport-failure-measurements.json)与[摘要](../reports/day41/transport-failure.txt)保留。

补充了可配置有限 Tomcat accept-count=512，并记录实际运行中的 acceptCount/maxConnections/maxThreads、异常因果链；客户端超时/重试和零错误断言不变。锁定 Boot3.5.16 本地配置元数据确认原默认为 100/8192/200，文档也说明操作系统可能采用不同队列大小，因此不把此配置当作唯一故障原因的证明。

最终第四轮 20 项真实 IT（负载及边界 4、原 Lua 8、原受理 8）和 14 项普通检查于 15:28:14 全部通过，失败/错误/跳过均为 0，用时 3:50；新增类 122.6 秒。本机实际运行配置为 Tomcat 512/8192/200，入口并发 4、积压 24。100/200/500 档各 HTTP 受理 4、库存确认 4、预期拒绝 96/196/496，系统错误/未决均 0；受理率和全请求成单率为 4%/2%/0.8%，受理后成单率均 100%，后者分母只有各档的 4 个持久受理，不能掩盖大量拒绝。三档占用、资格、reserved、预占行量、RESERVE 流水及其增量、原命令回执、Outbox/Inbox 均为 4，实物仍为 4。[实际命令与逐类结果](../reports/day41/local-verification.txt)

原始延迟样本和环境保存在 [JSON](../reports/day41/local/measurements.json)，展示见 [Markdown 表格](../reports/day41/local/load-report.md)与[独立 HTML](../reports/day41/local/load-report.html)。观察总耗时约 1.88 秒、1.04 秒、30.78 秒，包含后续串行提交地址及后台自然推进；这不是生产 SLA。原 36 次连接失败和更早清理失败始终保留，不能因本次通过而省略。

## GitHub 验收

本机必要验收通过，准备按三组提交并正常推送 main；远程两轮完整 CI 未开始，尚未计为通过。运行说明、结果、失败和计划入口与源码一起审查，禁止混入用户的资料或 .gitignore 改动。

## 边界

进程内并发限制不是分布式 RPS 限流；SQL 跨实例协调依赖全部写入者部署本版且配置一致，本次只验单进程多连接。小额度和同机短突发不代表默认配置或整站容量，快拒绝延迟不能当成订单延迟。新增类实测约三分钟，因此把两轮 CI 原 40 分钟预算改为 50，未改变轮数和断言，预算不是已测耗时。旧池超时、释放失败、生命周期告警、中危、扫描公平性等保留；Day40 未决安装仍暂停。学习者本人复现和 v0.1 单列。
