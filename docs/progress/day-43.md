# Day43 指标与追踪

2026-12-31开始，2027-01-01收尾（北京时间），始终只做同一Day43，不按跨日递增。先核对 Day42 标签 CI52881779316、结项 CI52882037844 均 completed/success，目标分别 ed9afc5 与23d6a5e；独立结果没有和源码 CI52876297301 混记。本地起点23d6a5ef515a47779c91c0674f659dfa8b399253，用户 .gitignore、面试 PDF 目录、旧手册及 build_handbook.py 保留。

## 现状与最小方案

三个服务已有 Actuator，Trade 的 HTTP、库存命令及消息中已有原 traceId，但没有 Prometheus 导出、业务积压快照或监控部署。沿用 Boot3.5.16 BOM，只增加 registry；可选 observability profile 使用独立回环管理口，业务模型和迁移不动。

| 独立审查组 | 涉及文件 |
|---|---|
| 导出与关联 | 三服务 POM、application-observability.yml、MetricsConfiguration；TradeMetrics；TraceIds、relay/inbox、Inventory 授权后的日志关联 |
| 真实采集部署 | deploy/versions.env、deploy/observability 中 Prometheus、Grafana provisioning 与八面板；CI 配置检查和原始导出 artifact |
| 反例及证据 | MetricsConfigurationTest、原 FlashSaleOrdersIT 的新增场景、MonitoringProbe；运行说明、本进度、reports/day43 |

五项可观察验收：默认仍只有 health；诊断口独立且仅回环、main/env 不开放；JVM/池/订单中间态/积压/死信可查询；一次实际失败下单的 HTTP/MQ/Inventory trace 和日志一致；指标没有业务 ID 标签。最易失败的是管理口误暴露、SQL 故障被当作零积压，以及 MDC 跨线程丢失/遗留或被任意文本污染。

## 实施与验证记录

后台 SQL 采集与 scrape 分离，固定六个队列和固定订单状态。真实采集失败标不可用/NaN，不把未知写成零。Micrometer 框架负责 HTTP/JVM/实际 DataSource 指标。HTTP 路由维度有上限，业务 ID 类标签拒绝。消息及库存调度范围 finally 清理/恢复 MDC，Inventory 仅在内部认证后采用规范 UUID，日志不写凭据/正文/地址。

官方发布核对后拉取 Prometheus3.17.0、Grafana13.4.1 并锁定实际 digest，既有引擎镜像不变。首构建于14:57:43失败，40.718秒：NotificationInbox 新MDC变量 previous 与既有版本变量重名，改名 previousTrace。第二轮于15:02:18测试编译失败，28.174秒：Docker Java 与 Testcontainers 同名 Network 的通配导入歧义，改显式导入。两次均保留本机日志，不能算引擎验收通过。

第三轮于15:05:05结束，2:08；原7项真实成单场景通过，新增观测场景在管理口 Prometheus 返回404处失败，整组8项为1失败、0错误/跳过，14普通检查通过。跨真实MQ、Trade调度与Inventory的原trace日志和回执断言在该点前已执行，但未到达采集器验证，不冒充全链观测验收通过。核对 Boot 官方说明，SpringBootTest 默认不自动配置内存以外的 meter registry；显式加 AutoConfigureObservability 开启真实导出，不把404断言改成接受。

第四轮测试编译于15:07:27失败，23.166秒：锁定Micrometer1.15.12的SimpleMeterRegistry不能用于AutoCloseable语法；改为finally显式close，不升级库。上述失败原日志都保留，随后继续相同真实场景和通知Inbox回归。

第五轮于15:11:08结束，2:53，15真实IT为1失败、0错误/跳过，17普通通过。真实导出暴露 HTTP client 的 uri 含每个 attempt 的UUID；保持无业务ID的断言失败，按客户端 observation 在建 meter 前规范化路径，拒绝仍不安全的URI并同时限制client/server维度。另发现采集假设库存命令表有created_at，实际V19没有；改以所属本地订单创建时间定义该项年龄，明确不是命令排队时间，无新增迁移。原始失败日志保留本机，断言输出含临时夹具凭据，因此只归档脱敏摘要，不上传凭据或完整失败导出。

第六轮于 **15:17:09** 完成，Maven **3:13**，15项真实IT（FlashSaleOrders8含新增观测1、NotificationInbox7）及17普通全部通过，失败/错误/跳过均0；前者类110.1秒、后者37.31秒，包括引擎/JAR启动，不作服务延迟或容量结论。真实MySQL/Redis/MQ、独立Inventory JAR的失败订单为RESERVATION_FAILED，响应号、MQ登记信封、消费/调度日志、Inventory日志及两侧原回执trace一致。旧7项秒杀场景和7项Inbox场景没有降低断言。

真实Prometheus抓取三个管理socket均up=1、六个队列系列可查询；真实Grafana加载8面板、数据源健康及代理查询成功，8个面板PromQL向真实Prometheus执行均成功。当前Windows测试通过host.docker.internal访问回环管理端口，验证了Compose所用Desktop连接方式；Linux CI另用受控host forwarding，不宣称Linux生产Compose布局已验。provider探针仅启用无数据库业务profile的实际JAR，不冒充provider账本指标。管理端口、默认配置和标签负例见 [运行说明](../runbooks/day43-observability.md)。

主动更名本测试表产生真实采集失败，SQL未知显示NaN/available0，导出仍可访问；恢复表后available1。源码没有修改业务状态推进、价格、库存、幂等或迁移。客户端uri已实际变成模板，导出没有trace/attempt等UUID或凭据，实际标签键和LF规范化源码指纹见[验证JSON](../reports/day43/source-verification.json)，[真实日志摘录](../reports/day43/local-verification.txt)、[原始导出文本与指纹](../reports/day43/local-metrics.json)及[前次失败摘要](../reports/day43/earlier-failures.txt)均保留。导出文本放在JSON字段中，保留原HELP行空白，不为格式检查改写指标值。

暂停后补充 Trade/provider 默认 `/actuator/prometheus` 明确404断言；原命令曾因自动审批额度不足未执行，用户“继续”后按原审批流程重试。普通verify于 **20:03:22** 通过17项，34.280秒，生产代码与第六轮相同，仅补强默认关闭断言。[默认复验](../reports/day43/default-verification.txt)独立保留。Compose配置检查和锁定Prometheus promtool语法检查也通过，无长期部署或数据卷删除动作。

## 远程首轮与重放驱动核对

三组正常推送为 `c28205690eabd776f76d896a8e38fd544a45f143` 导出/关联、`22cd3c447581169959739970a5992a0b996c7d63` 监控部署、`4f10de5259a2a5a9008711be20690cc79063c617` 测试/本机证据。[CI52961445086](https://github.com/JoeyXXia/trade-java/actions/runs/52961445086) attempt1 checks163974996107通过，但integration163975662504失败，updated_at为2026-12-31T12:24:20Z（北京时间20:24:20）。首轮完整reactor16:17，Trade197中1失败、0错误/跳过，第二轮未开始，不能算整体验收完成。

新增Day43场景在该Linux作业实际通过，三个目标、Grafana8面板/查询、失败订单trace/原回执及NaN负例均有[日志证据](../reports/day43/ci-initial-recovery-failure.txt)。失败为既有 NotificationRecoveryIT.realBrokerDeadLetterReplayKeepsIdentityAndSingleBusinessEffect 第61行：新消费者启动后seek旧offset，再等待15秒未取到重投。该窗口还未进入Inbox的业务处理；同时出现的历史数据库回收告警不能被当作此失败唯一原因。

原序列本机于20:29:14定向复验8项真实IT及17普通全部通过，2:43，未复现超时。核对锁定 [RocketMQ5.3.1客户端实现](https://github.com/apache/rocketmq/blob/rocketmq-all-5.3.1/client/src/main/java/org/apache/rocketmq/client/impl/consumer/DefaultLitePullConsumerImpl.java)，assign支持启动前配置，后台拉取与seek存在并发执行窗口。只调整该测试驱动为先assign并pause、再start、核原队列、seek原真实offset、最后resume，避免测试的首次拉取先于定位；不更改生产消费者、轮询/退避、15秒条件、消息原字节/ID或DEAD禁止直入Inbox及单次效果断言。未取得失败时拉取线程与Broker快照，不声称这是唯一根因或生产消息恢复已因此修复。

新驱动于20:32:07完成真实8项恢复IT及17普通，零失败/错误/跳过，用时2:23；恢复类109.4秒。另把三服务诊断口与业务口的比较改成整数，补08080与8080表示相同端口的拒绝负例，避免文本表示影响独立端口校验；普通17项于20:33:10通过，47.366秒。相对首个受测源，运行/部署/前端路径只变更3个端口配置检查类及2个测试文件，没有修改生产消费者、调用预算、指标口径、业务状态或镜像。[实际复验摘录](../reports/day43/recovery-and-guard-verification.txt)和[五文件指纹及边界](../reports/day43/post-ci-fix-verification.json)保留。

## 最终远程验收与结项

修正受测源 `2d2ef35d810901d6df46141414b744d724fd6897` 已正常推送 main。[CI52965497996](https://github.com/JoeyXXia/trade-java/actions/runs/52965497996) attempt1 已独立核对 completed/success，updated_at为 **2026-12-31T13:08:31Z（北京时间21:08:31）**；checks163988462629、integration163988968957均成功。两轮完整reactor分别 **16:10 / 15:34**，每轮 Trade197、Inventory8、provider8 共 **213项真实IT和17项普通检查**，逐类失败/错误/跳过均0；前端10文件33项、构建3.43秒及原high审计门槛通过，仍保留4个中危。[逐类与追踪证据JSON](../reports/day43/ci-verification.json)和[实际日志摘录](../reports/day43/ci-final-summary.txt)归档，首次失败不因这次成功而删除。

新观测场景和原死信重放在两个完整轮次均通过。每轮真实Prometheus抓到三个管理目标up1、六队列，真实Grafana8面板、所有PromQL及数据源代理查询通过；Linux明确使用Testcontainers的host.testcontainers.internal受控转发。两轮失败下单均为真实库存不足，响应/MQ信封/消费日志/调度日志/Inventory原回执trace一致；诊断main404、低基数标签、真实SQL故障NaN以及恢复均通过。它是指定环境下的功能证据，不把host forwarding当作生产Linux Compose验收，也不声称首次超时的唯一根因已证明。

既有Day41负载类随回归重跑。第一轮100/200/500档受理11/11/17、429为89/189/483、各确认4单、释放7/7/13；第二轮受理7/11/21、429为93/189/479、各确认4、释放3/7/17；六档系统错误/未决均0。[本次CI1原始JSON](../reports/day43/ci-round-1-load.json)和[本次CI2](../reports/day43/ci-round-2-load.json)独立保存，不替换Day41原始实验，不宣称默认配置容量或SLA。

旧库存500梯度本次两轮均125预占成功/375不足，成功的125个唯一预占全部释放对账；这不抹掉历史Day41的32次、Day40的167/386及200档36次池超时，更早本机释放失败也保留。日志27行匹配scheduled task error、162行匹配closed connection，行数不是独立事故数，未声称修复。中危、券EXPIRED、扫描公平性、全程读体截止、原Outbox/Day23规范化和未决Redis重建等既有限制继续保留。

2027-01-01收尾时再次正常fetch核对main为受测源，远程v0.2–v0.6全部对象与peeled目标实核不变；[结项树与历史标签核对](../reports/day43/closure-evidence.json)保留。结项只更新本日文档和真实CI数据，backend/web/deploy/POM/.mvn/.github/scripts与已通过两轮CI的2d2完全一致；结项文档独立CI另行跟踪，不能预填通过。不新建或移动工程标签，不补学习v0.1。

Day43工程及必要验收完成。下次先核对结项独立CI与在途工作，再选Day44；本轮不推进Day44，不修改工作日08:55/14:55或独立周日15:25PDF任务。个人复现与v0.1仍单列。未接入W3C spans/支付全链追踪、跨主机鉴权、浏览器视觉验收或生产容量认证，运行说明继续明确这些边界。

## 2027-01-01 结项独立检查跟进

结项 `6ba382dbee1874b8a3a6d988b3a04431613fbb5e` 的 [CI53063299280](https://github.com/JoeyXXia/trade-java/actions/runs/53063299280) attempt1 completed/failure，updated_at为2027-01-01T00:37:57Z。checks164313233949在读取Boot3.5.16父POM时遇到Maven Central **HTTP429**，构建未能读取项目；本次后端/前端测试未开始，integration164313624854跳过。该结果与受测源2d2的两轮成功独立记录，不能把跳过算成通过，也不能据此声称业务回归失败。

已尝试通过连接器正常重跑失败作业，但GitHub返回403 Resource not accessible by integration，未执行重跑。仅将[真实失败摘录](../reports/day43/closure-central429.txt)及本段正常提交，触发原工作流；不创建空提交，不安装工具、不读取凭据、不更换依赖/镜像/仓库或放松检查。新提交的结果以其GitHub Actions及后续任务状态记录为准；本段写入时尚未预填恢复成功。若同样限流再次出现，不用重复文档提交循环触发。本轮继续收尾Day43，不开始Day44。
