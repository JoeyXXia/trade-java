# Day43 指标与追踪

2026-12-31（北京时间）。先核对 Day42 标签 CI52881779316、结项 CI52882037844 均 completed/success，目标分别 ed9afc5 与23d6a5e；独立结果没有和源码 CI52876297301 混记。本地起点23d6a5ef515a47779c91c0674f659dfa8b399253，用户 .gitignore、面试 PDF 目录、旧手册及 build_handbook.py 保留。本轮只做 Day43。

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

本机必要验收已通过，远程完整两轮CI仍待提交后取得真实结果；没有预填远程通过。未接入W3C spans/支付全链追踪、跨主机鉴权、浏览器视觉验收或生产容量认证；这些边界与历史限制在运行说明保留。个人复现与 v0.1 仍单列，本轮不提前 Day44。
