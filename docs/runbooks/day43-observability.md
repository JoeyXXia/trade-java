# Day43 指标与关联追踪

沿用 Java21/Boot3.5.16 BOM 管理的 Micrometer，三个服务只增加 `micrometer-registry-prometheus`；不更换业务框架、不改迁移、不加入 tracing 存储服务。默认配置继续只暴露 health。可选 `observability` profile 将 health/prometheus 放在独立回环管理端口：Trade18080、Inventory18082、provider18081；业务 HTTP 端口继续原值。不要把管理端口改成业务端口或非回环地址，配置检查会拒绝。

## 启动与查询

先按 [数据库](day2-local.md)、[库存 Saga](day31-inventory-saga.md)、[秒杀恢复](day39-flash-sale-recovery.md)准备实际使用的业务环境。数据库迁移与账号配置继续显式执行，监控启动不迁移、不 seed、不清库。给原有服务启动参数的 profiles 追加 `observability`，不同进程可显式指定：

```powershell
# 追加到各自原有 java -jar 启动参数，保留各服务已有业务 profiles 与私有环境变量。
# Trade:     --management.server.port=18080
# Inventory: --management.server.port=18082
# Provider:  --management.server.port=18081
Invoke-RestMethod http://127.0.0.1:18080/actuator/health
Invoke-WebRequest http://127.0.0.1:18080/actuator/prometheus
```

三个管理 socket 的 address 固定配置为 127.0.0.1；端口通过每进程 `MANAGEMENT_PORT` 或 CLI 指定。管理 profile 下业务端口 `/actuator/prometheus` 为 404，管理端口 `/actuator/env`、`/beans` 仍不暴露。配置校验允许测试使用随机独立端口 0。内网边界是操作系统 socket，不以登录买家角色开放指标；本地宿主机及 Docker Desktop 本身属于受信任开发环境。

`deploy/versions.env` 新锁定 Prometheus3.17.0 与 Grafana13.4.1 的 tag+manifest digest，不变更既有 MySQL/Redis/MQ/Nacos 镜像。为 Grafana 设置私有 `GRAFANA_ADMIN_PASSWORD` 环境变量后执行：

```powershell
docker compose --env-file deploy/versions.env -f deploy/observability/compose.yml config --quiet
docker compose --env-file deploy/versions.env -f deploy/observability/compose.yml up -d
Invoke-RestMethod http://127.0.0.1:19090/-/ready
Invoke-RestMethod http://127.0.0.1:19090/api/v1/targets
# Grafana 本地端口 13000，以 admin 和自己设置的私有口令登录。
```

Compose 仅发布宿主机回环 19090/13000；Prometheus 以 Docker Desktop 的 `host.docker.internal` 访问三管理 socket。未启动的服务显示 up=0，不假装健康。数据源 UID `commerceflow-prom`，仪表盘 UID `commerceflow-day43`，数据源和八个面板自动 provisioning，无需手工导入。密码不进仓库；已有 Grafana 数据卷的管理员密码不会因重新设置环境变量自动重置。Prometheus 保留 24h/256MB 两种上限，先到者生效；Grafana/Prometheus 数据卷由用户管理，停止服务不会自动删除数据。

此 Compose 面向当前 Docker Desktop 宿主机进程布局，不宣称 Linux 宿主回环可通过 Docker bridge 直接访问。Linux CI 使用 Testcontainers 受控 host-port forwarding 验证同样的应用/采集链，不能把它当作生产 Linux Compose 已验收。其他部署布局应在受限网络内显式配置采集目标，不直接把管理 socket 改成公网监听。TLS、多主机认证和告警平台不在本日实现范围。

## 指标口径

| 指标族 | 维度与来源 | 解释 |
|---|---|---|
| `http_server_requests_seconds_*` | Spring MVC 的 method/status/规范化 uri 等 | HTTP 结果；业务库存拒绝可能仍返回 200，不等于 HTTP5xx |
| `jvm_memory_used_bytes` 等 | 既有 Actuator JVM binder | 实际 JVM 指标，不是 Day43 压测结论 |
| `hikaricp_connections_*` | 有实际 DataSource 的进程及 pool | 活跃、空闲、等待；无数据库进程不伪造连接池数据 |
| `commerceflow_orders{state}` | Trade SQL 聚合，固定状态及 OTHER 桶 | 包含 RESERVING、RESERVATION_FAILED 等，其他状态不产生任意标签 |
| `commerceflow_backlog{queue}` | 六个固定队列 | 原通知 Outbox、库存命令、秒杀 Outbox、attempt 恢复、通知重试、通知 DEAD |
| `commerceflow_backlog_oldest_seconds{queue}` | 同一条件中最老 created_at 到 DB NOW 的年龄；库存命令用所属本地订单创建时间 | 库存项是未决订单年龄，不冒充命令本身排队时长；其余为对应记录年龄，空队列为 0 |
| `commerceflow_snapshot_available` | 最近一次整组查询是否成功 | 未取到/失败为 0；成功为 1 |
| `commerceflow_snapshot_age_seconds` | 上次成功后单调时钟时间 | 未成功过为 NaN；失败不重置成功时间 |
| `commerceflow_snapshot_failures_total` | 实际 SQL 采集失败次数 | SQL 异常不导致把未知计成零 |

Trade 在 `database & observability` 下启用后台快照：专用 scheduler 默认 5 秒一次，七次固定聚合查询，每条 statement 配置 2 秒预算；导出读取完整发布的内存快照，不在 scrape 中执行 SQL。成功只表示这组读取完成，不是跨表同一时刻的财务对账。失败清空可读数值为 NaN、available=0，保留上次成功年龄。每查询预算不是整轮/端到端硬截止，也没有测大数据全表聚合成本；默认 5 秒是配置而非 SLA。列依赖既有 V26；没有该数据模型时会显示快照不可用，不代做迁移。未启用 database 时没有业务队列指标。

所有自定义标签只用有限 state/queue；通用 MeterFilter 拒绝 orderId/userId/buyerId/traceId/attemptId/eventId/commandId（包括下划线形式），也拒绝仍含动态 UUID/数值路径或 query 的 uri。客户端 observation 在创建指标前去掉 query/fragment/authority、将 UUID 和数值路径段替换为模板，避免只靠事后映射却保留原 meter ID 缓存。HTTP 客户端/服务端 uri 值另限制最多 100 个；未声称能识别未来任意业务 slug，新增出站 URL 仍须使用模板并审查。计数/耗时中不能按原始 URL、错误正文或订单逐个建时间序列。JVM area/id、连接池 pool 是框架固定维度，不因业务对象增加。Prometheus instance 为采集 socket，trace 只出现在日志和持久信封中。

## 一次失败下单的定位步骤

1. 保存提交 `/api/flash-sale-attempts/{id}/orders` 响应的 `X-Trace-Id`；这是本地新生成号，不接纳公网传入号作为可信审计标识。
2. 以该号定位 `phase=flash_sale_consume` 日志。原登记的 MQ 信封携带此号，消费范围内设置 MDC，finally 恢复前值；载荷/Inbox 原哈希和事务规则保留。
3. 定位 `phase=inventory_dispatch`，其 trace 来自持久库存命令；原命令通过 HTTP 传递 `X-Trace-Id`，Inventory 验证内部 bearer 与规范 UUID 后记录 `phase=inventory_http`。没有验证身份的 header 不成为 Inventory 日志关联依据。
4. 对照 attempt/order 的 RESERVATION_FAILED、Trade 原库存回执与 Inventory 原回执相同 trace。实际库存不足不应被说成网络故障或成功订单；已应用的拒绝结果日志为 RECORDED，失效确认权为 STALE，未知重试为 RETRY。
5. 用 `commerceflow_orders{state="RESERVATION_FAILED"}` 和积压图判断数量，用 trace 查具体因果；不要给指标增加 orderId 标签。

旧通知 Inbox 同样在独立 MDC 范围内关联并恢复，原业务载荷保持不变。历史非规范 UUID 的 trace 仅在日志中替换为新安全 UUID，不把换行或任意文本写入 MDC；不声称可补回历史端到端关联。本日是已有请求号的 HTTP/MQ 关联，不是 W3C traceparent/span/sampling 实现，也未接入 Tempo/Zipkin。已验收失败分支为 Trade→MQ→Trade→Inventory；提供方仍有其原独立请求号，不宣称支付全链路 trace 已打通。

## 验证与边界

```powershell
. ./scripts/env.ps1
$env:MAVEN_USER_HOME = Join-Path $PWD '.tools/maven-user'
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=FlashSaleOrdersIT,NotificationInboxIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
```

新观测场景复用真实 MySQL、Redis、MQ 及独立 Inventory JAR，制造库存不足，核同一 trace 的 MQ/Trade 日志与库存日志/账本。另起无数据库业务 profile 的 provider JAR 证明第三个 JVM 导出；不冒充真实 provider 账本指标。真实 Prometheus 抓取三个目标，真实 Grafana 读取共享 provisioning、查询实际数据源，八个面板 PromQL 都向 Prometheus 验证；未声称进行浏览器视觉验收。

通过更名本测试的 notification_failure 表制造真实 SQL 失败，验证导出仍可响应且队列为 NaN，再 finally 恢复；只作用于隔离测试库。配置与标签的单元反例不替代引擎验收。实际结果、失败修正、源码版本及未测范围见 [Day43 进度](../progress/day-43.md)。历史超时、释放失败、清理告警、中危、扫描公平性、读体截止与 Day23 规范化等限制继续保留，观测不能充当修复证明。

官方资料：[Boot3.5 管理端口](https://docs.spring.io/spring-boot/3.5/reference/actuator/monitoring.html)、[Boot 指标](https://docs.spring.io/spring-boot/3.5/reference/actuator/metrics.html)、[Prometheus 配置](https://prometheus.io/docs/prometheus/latest/configuration/configuration/)、[Grafana provisioning](https://grafana.com/docs/grafana/latest/administration/provisioning/)、[Prometheus3.17.0](https://github.com/prometheus/prometheus/releases/tag/v3.17.0)、[Grafana13.4.1](https://github.com/grafana/grafana/releases/tag/v13.4.1)。
