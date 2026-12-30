# Day41 秒杀入口限制、背压与分档实测

沿用锁定版本、V26、既有 Redis/MQ、独立 Inventory 和支付提供方。应用不自动迁移、清库或补满 Redis。本日不引入服务、依赖或框架。

## 两层限制

`database` profile 下的受理写入统一执行以下保护，不能混跑旧写入者：

- 进程内 `Semaphore.tryAcquire()` 限制同时执行的秒杀 POST；不排队等许可，满时立即 429 `FLASH_SALE_BUSY`、`Retry-After: 1`。路径覆盖创建受理以及原号的 admission、orders、checkout；GET 和管理恢复入口不占此闸门。
- 已验证签名的请求在查询账号 SQL 之前进入闸门；拿到许可后仍执行原账号启用状态、真实角色和对象授权检查。匿名/无效 JWT 仍由原认证链拒绝。`finally` 在成功、权限拒绝和数据库/网络异常后都归还许可。它不限制后台任务，也不是全局 RPS 或分布式令牌桶。
- 每个活动用数据库活动行排他锁，在 READ_COMMITTED 事务中先查已有有效受理，再计算 `qualification_held=TRUE AND order_id IS NULL` 的数量并新增。范围包括尚未取得成单结果的 PENDING_ADMISSION/PREPARED/QUEUED/REJECTED/RELEASING。满时 429 `FLASH_SALE_QUEUE_FULL`、同样 Retry-After；同买家同活动重试返回原号，不增加位置。
- 只有成单关联已提交或确认释放资格后才空出位置。提高客户端重试频率、改受理号或把 Redis 剩余量当作待办数量都不能绕过 SQL 上限。已存在的待办不会因降低配置而被删除。

默认配置为并发写入 8、单活动积压 128。使用 `flash-sale-admission` 时可通过 `FLASH_SALE_MAX_CONCURRENT_WRITES`、`FLASH_SALE_MAX_PENDING_ATTEMPTS` 设置；其他 database 教学组合也执行限制，可用 `--commerceflow.admission.max-concurrent-writes=...`、`--commerceflow.admission.max-pending-attempts=...` 指定。并发允许 1..128、积压 1..10000，启动时拒绝非法配置。所有写入实例必须部署本版并采用一致积压配置；本次只验证单进程、多数据库连接，不声明跨主机验收。

`flash-sale-admission` 还将 Tomcat 待接连接队列设为有限的 512（`FLASH_SALE_ACCEPT_COUNT` 可配置），不改变原最大连接数/工作线程。HTTP 之前的连接拒绝无法由应用闸门转换为 429；初测曾在 500 档观察到 36 次 ConnectException，不能把调节后的结果视为已证明唯一故障原因。Tomcat 说明该队列受操作系统行为影响，参数不是应用积压数，也不是无损接入承诺：[Tomcat 10.1 HTTP Connector](https://tomcat.apache.org/tomcat-10.1-doc/config/http.html)、[Spring Boot 属性目录](https://docs.spring.io/spring-boot/3.5/appendix/application-properties/index.html)。本次 JSON 记录实际运行中的 acceptCount、maxConnections 和 maxThreads，实际改善与否以复验为准。

```mermaid
flowchart LR
  A[签名与JWT验证] --> B{进程写入许可}
  B -->|无许可| C[429 BUSY]
  B -->|有许可| D[当前账号与权限检查]
  D --> E[活动SQL锁: 原号查询/积压计数/新增]
  E -->|已满| F[429 QUEUE_FULL]
  E -->|原号或新增提交| G[202 持久意图]
  G --> H[原号checkout/Redis/MQ/Inventory]
  H --> I[库存确认后才可支付]
```

## 分档实验定义

新 `FlashSaleLoadIT` 用真实引擎、独立库存及提供方 JAR。预先创建不同 SQL 买家并通过本应用的真实 `JwtEncoder` 发令牌，令牌不写入报告；测量内仍通过 HTTP、JWT 验签和账号 SQL。没有把登录 BCrypt/登录限流混入秒杀实验，也未测付款。

100、200、500 个虚拟线程客户端同步放行，各发送一次创建受理请求。记录 202、两类预期 429、其他 HTTP/传输结果和每次客户端延迟；首轮请求不重试以掩盖错误。随后对数据库中已有的**原受理号**提交收件信息，工作者自然调度 Redis 入场、Outbox、真实 MQ 消费、库存 Saga 确认。负载轮次不手动派发、不提前租约或订单到期、不清 Redis。最多观察 90 秒，超时仍显示未决，不记成功。

实验配置是入口并发 **4**、活动积压 **24**、活动额度和远程实物 **4**、工作者扫描 **50ms**；三档同一进程顺序运行、每档新活动/SKU，前档的待付款订单保留。这是受控小额度一致性与过载实验，**不是默认 8/128 配置的容量验收**。扫描加快不改变原 30 秒恢复等待或 15 分钟业务到期，也不等于生产恢复 SLA。

统计必须同时列出：

| 指标 | 分子 / 分母或定义 |
|---|---|
| HTTP 受理率 | 首次请求返回 202 / 全部客户端；只是意图已保存 |
| 全请求最终成单率 | ORDER_SUBMITTED 且订单 PENDING_PAYMENT / 全部客户端 |
| 受理后成单率 | 同一库存确认订单数 / 实际持久受理数 |
| 系统错误 | 5xx、协议异常或传输未知；不并入 429 或库存不足 |
| 未决 | 截止时既不是已释放，也不是已确认库存的待付款订单 |
| 延迟 | 首轮回环 HTTP 客户端观测；全部请求和已受理请求 P95 分列 |
| 总观察耗时 | 从突发放行至结果采样，含后续串行提交地址，非纯后台耗时 |

必须核对 SQL 活动占用、持有资格、远程 physical/reserved、预占行数量、RESERVE 流水和数量增量、原命令回执、Outbox/Inbox 及释放数；本实验三档每档都需真实确认 4 单，不能靠全部拒绝得到“通过”。独立 Inventory 夹具账号初始化实物，之后预占及回执走真实服务链路。延迟样本包含快速 429，不把低 P95 当作订单创建耗时。

## 复现与结果展示

```powershell
. ./scripts/env.ps1
$env:MAVEN_USER_HOME = Join-Path (Get-Location) '.tools/maven-user'
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=FlashSaleLoadIT,FlashSaleAdmissionIT,FlashSaleAttemptsIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify

python -X utf8 scripts/summarize-day41-load.py `
  --input backend/trade-service/target/day41-flash-sale-load.json `
  --output-dir docs/reports/day41/local `
  --source-label '实际运行及提交来源见local-verification.txt'
```

仅在运行成功并核对日志后发布报告。脚本把实际 JSON 渲染为 Markdown/HTML 表格，未测档位显示“未测”，不合成结果。原始 JSON 保留各档全部及已受理延迟样本、分类计数、环境与状态；CI 同时保留 `DAY41 LOAD_REPORT` 日志和最后一轮 JSON artifact。

独立用例还验证积压 23 时 20 个并发新买家只能插入 1 个、满额同号重试、成单后可新占一位；占满入口许可验证 429/Retry-After/无新增、查询仍可用，失效账号在闸门可用后仍 401；真实 SQL CHECK 故障后无意图提交且许可归还。人工占许可、CHECK 注入属于边界验收，不混入三档测量。

原 `FlashSaleAdmissionIT` 的 12 买家 Lua 原子性实验显式提供 16 个入口许可，以继续独立验证 3 入场/9 售罄；没有删除或降低原断言，新入口限制由独立实测覆盖。

新增类首轮实际运行约 179.5 秒（其中结束清理存在错误），结合 Day40 两轮完整 CI 的 19:03/17:29，把既有两轮作业预算由 40 改为 50 分钟，测试命令、轮数和断言不变。50 分钟是作业预算，不能填写为已测 CI 耗时，真实完成结果另记。

本次受测源 CI52704107505 两轮完整回归实测 19:40/19:36，集成作业连同准备/收尾实际 40:28；详见 [CI原始摘录](../reports/day41/ci-final-summary.txt)。[第1轮](../reports/day41/ci-round-1/load-report.md)与[第2轮](../reports/day41/ci-round-2/load-report.md)的 JSON、表格及 HTML 分别保留，本机数据不替代远程数据。

## 保留限制

同机短突发、极小库存、预置身份、测试扫描节奏不能推出稳态吞吐、开放互联网延迟、登录/付款容量或多节点 HA。本项目历史库存压力中的连接池超时、释放失败、调度生命周期告警、4 个中危、券 EXPIRED、扫描公平性、全程读体截止、旧 Outbox/Day23 规范化边界都仍需单独保留。Day40 未决重建仍保守暂停；不借压测新增重置、补满或丢弃未知结果的入口。
