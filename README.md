# CommerceFlow Java

分布式电商交易与订单履约学习项目。已完成身份底座、商品目录、库存预占、可选详情缓存、权威计价/优惠券、幂等下单及Day15独立模拟支付提供方。Day16验签回调、原子支付确认及模拟支付页已实现；后续已实现Outbox发布与Inbox通知消费，最新恢复机制及验收状态见下方Day记录。

[身份运行手册](docs/runbooks/identity.md) · [Day 3 验收](docs/progress/day-03.md) · [Day 4 验收](docs/progress/day-04.md)

[Day 5 对象授权与审计验收](docs/progress/day-05.md)

[Day 6 前端运行手册](docs/runbooks/day6-web.md) · [Day 6 实际进度与验收](docs/progress/day-06.md)

[第一周安全链路](docs/architecture/week1-security.md) · [版本与身份ADR](docs/architecture/adr-001-week1-baseline.md) · [Day7复盘与短演示](docs/progress/day-07.md)

[商品目录运行/API手册](docs/runbooks/day8-catalog.md) · [Day8实际进度与验收](docs/progress/day-08.md)

[库存运行/API手册](docs/runbooks/day9-inventory.md) · [Day9实际进度与验收](docs/progress/day-09.md)

[Day10库存并发实验与真实失败分类](docs/progress/day-10.md)

[Day11商品缓存运行手册](docs/runbooks/day11-catalog-cache.md) · [缓存故障与竞态验收](docs/progress/day-11.md)

[Day12权威计价与券运行手册](docs/runbooks/day12-pricing-coupons.md) · [计价与预占验收](docs/progress/day-12.md)

[Day13幂等下单运行手册](docs/runbooks/day13-orders.md) · [订单、回滚与响应丢失验收](docs/progress/day-13.md)

[第二周ER与金额/库存规则](docs/architecture/week2-order-model.md) · [Day14复盘与失败状态演示](docs/progress/day-14.md)

[Day15提供方运行与签名协议](docs/runbooks/day15-provider.md) · [独立存储/进程与墓碑验收](docs/progress/day-15.md)

[项目计划](docs/planning/CommerceFlow-Java-项目总计划.md) · [Day 1 约束](docs/architecture/day1-constraints.md) · [版本与支持状态](docs/architecture/versions.md) · [Day 1 进度](docs/progress/day-01.md)

[Day 2 启动与测试手册](docs/runbooks/day2-local.md) · [Day 2 实际进度与验收](docs/progress/day-02.md)

## 目录与边界

```text
backend/
  contracts/             仅预留 DTO/事件契约
  trade-service/         前四周的模块化单体，端口 8080
  payment-simulator/     独立模拟提供方，健康/provider profile，端口 8081
  inventory-service/     第五周拆分预留，当前不是 Maven 模块
  compatibility-probe/  可选 profile；不参与业务部署
web/                     Vue 3 + TS + Vite，端口 5173
deploy/                  镜像锁、MySQL/Redis Compose、独立账号初始化
docs/                    计划、约束、版本、进度与验证证据
scripts/                 Windows 本地实验辅助脚本
```

## 本地构建与启动

要求 JDK 21、Node 22（>=22.12，当前 engines 限制 22.x）、npm 10，Windows 辅助脚本要求 PowerShell 7。Maven Wrapper 固定 3.9.11，首次运行需联网。当前 Boot 3.5 已结束 OSS 支持，仅作本地学习；详见版本说明。

**所有 Maven 命令在仓库根目录执行**，以便 `.tools/m2` 本地缓存路径一致。PowerShell：

```powershell
# 已设置 JAVA_HOME 时使用该 JDK；否则寻找 .tools/jdk-21*。
. ./scripts/env.ps1
# 可选：将 Wrapper 下载缓存也放进项目，避免写入用户目录。
$env:MAVEN_USER_HOME = Join-Path (Get-Location) '.tools/maven-user'
./mvnw.cmd -B -ntp verify
java -jar backend/trade-service/target/trade-service-0.1.0-SNAPSHOT.jar
```

另开根目录终端可启动支付模拟器的默认健康profile；业务API需按Day15手册配置独立数据源和签名密钥后启用provider profile：

```powershell
. ./scripts/env.ps1
java -jar backend/payment-simulator/target/payment-simulator-0.1.0-SNAPSHOT.jar
```

前端终端：

重新构建后端 JAR 前先停止对应 java 进程；重新执行 npm ci 前先停止 Vite。Windows 会锁住运行中的 JAR/esbuild.exe。

```powershell
cd web
npm ci
npm test
npm run dev
```

打开 [本地前端](http://127.0.0.1:5173)，点击“检查后端健康”，应显示 UP。登录与身份页面需按身份手册启用database profile。Vite 将 `/api`、`/actuator` 代理到 Trade 服务，不需要放开 CORS。前端 build 的部署反向代理留待部署阶段，`npm run preview` 仅适合静态预览。

```powershell
Invoke-RestMethod http://127.0.0.1:8080/actuator/health
Invoke-RestMethod http://127.0.0.1:8081/actuator/health
cd web
npm run build
npm audit --audit-level=high
```

两个服务绑定 127.0.0.1；Actuator 仅暴露 health、无详情，env/beans 应返回 404。应用仍不依赖 MySQL/Redis/Nacos/MQ 即可启动。Day 2 的数据库迁移必须显式执行，不随应用启动；没有演示账号或自动 seed。

macOS/Linux 可设置 JDK 21 的 JAVA_HOME 后在根目录运行 `./mvnw verify`，其余 java/npm 命令相同；本次仅实测 Windows PowerShell，未宣称跨系统验收。

## Nacos / RocketMQ 兼容性实验

不连接中间件的启动/依赖/兼容性负例：

```powershell
./mvnw.cmd -B -ntp -Pcompatibility verify
```

默认跳过两个 live 测试，不能用默认通过宣称真实注册/收发成功。真实实验需要 Nacos 3.0.3、RocketMQ Broker + NameServer 5.3.1。当前 Windows 无 Docker，使用发行包实测：

1. 将 [Nacos 3.0.3 zip](https://github.com/alibaba/nacos/releases/download/3.0.3/nacos-server-3.0.3.zip) 解压至 `.tools/nacos`。
2. 将 [RocketMQ 5.3.1 zip](https://archive.apache.org/dist/rocketmq/5.3.1/rocketmq-all-5.3.1-bin-release.zip) 解压至 `.tools/rocketmq-all-5.3.1-bin-release`。
3. 确保 8848、9848、9849、18880、9876、10909–10912 未占用；使用隔离的本地开发环境。探针未配置客户端鉴权，中间件不可用于公网。
4. 在根目录执行以下命令。检查 `.tools/nacos.out.log`、`.tools/namesrv.out.log`、`.tools/broker.out.log` 均启动成功后再跑测试；失败不能仅靠进程存在判断就绪。

```powershell
./scripts/start-day1-middleware.ps1
./mvnw.cmd -B -ntp -Pcompatibility '-Dmiddleware.live=true' verify
./scripts/stop-day1-middleware.ps1
```

也可使用已有同版本环境，传入 `-Dnacos.address=127.0.0.1:8848`、`-Drocketmq.namesrv=127.0.0.1:9876`。探针注册随机服务名并注销，MQ 创建随机 topic/group、只读回自己刚发送的消息；本地实验数据在 `.tools/runtime`。这只证明版本组合与基础通信，不证明 Outbox、ACK 重投、事务消息或业务一致性。

## 验证与学习

测试包括真实 HTTP 健康检查、诊断端点负例、Cloud compatibility verifier 负例，以及可选真实 Nacos/MQ 通信。JDK 17 应在 Enforcer 的 RequireJavaVersion 阶段失败。人工复现清单与实际执行结果见 [Day 1 日志](docs/progress/day-01.md)。

```powershell
./mvnw.cmd -B -ntp -Pcompatibility org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree '-DoutputFile=target/dependency-tree.txt'
```

前端提交 package-lock，后端固定 parent/BOM/插件并保存实际依赖树。集成测试显式使用 `-Pintegration verify`，普通 verify 不执行容器测试。Day15独立模拟提供方已实现，数据边界、验收与未完成项见当日报告；Day16本地验收通过，见[支付接入](docs/runbooks/day16-payments.md)和[验收报告](docs/progress/day-16.md)；Day17超时关闭已实现，见[关闭仲裁](docs/runbooks/day17-closure.md)和[进度](docs/progress/day-17.md)；Day18全额退款已实现，见[退款运行手册](docs/runbooks/day18-refunds.md)与[验收进度](docs/progress/day-18.md)；Day19模拟拣货/发货/签收已实现，见[履约手册](docs/runbooks/day19-fulfillment.md)与[验收进度](docs/progress/day-19.md)；Day20退货验收与Vue时间线已实现，见[运行说明](docs/runbooks/day20-returns-timeline.md)及[验收报告](docs/progress/day-20.md)；Day21第三周复盘见[状态边界与时序](docs/architecture/week3-payment-refund-model.md)、[双演示复现](docs/runbooks/day21-review.md)和[进度](docs/progress/day-21.md)；Day22接入与验收记录见[普通消息运行手册](docs/runbooks/day22-messaging.md)和[进度](docs/progress/day-22.md)，两轮远程真实容器验收已通过；Day23实现与本机验收见[Outbox运行手册](docs/runbooks/day23-outbox.md)和[进度](docs/progress/day-23.md)，本机完整及远程两轮真实容器验收均通过；Day24已完成[Inbox与通知消费](docs/runbooks/day24-inbox.md)及[真实验收](docs/progress/day-24.md)，本机完整一次与远程两轮均Trade113/provider8项IT通过；Day25已完成[版本与SQL死信恢复](docs/runbooks/day25-recovery.md)及[验收](docs/progress/day-25.md)，修正后15项定向及远程两轮Trade121/provider8项IT通过；Day26已完成[扫描任务租约与审计](docs/runbooks/day26-scans.md)及[验收](docs/progress/day-26.md)，最终23项本机真实定向与远程两轮完整Trade128/provider8项IT通过；Day27已完成[消息故障窗口](docs/runbooks/day27-broker-failures.md)与[真实验收](docs/progress/day-27.md)，最终4项本机定向及远程两轮每轮Trade132/provider8项IT通过，CI安装包下载429已以同版同校验和官方归档修正；Day28已完成[核心对账与复盘](docs/runbooks/day28-core-review.md)及[必要验收](docs/progress/day-28.md)，本机完整及远程两轮各Trade134/provider8项IT通过，[工程v0.4](docs/releases/v0.4-engineering.md)标签已推送；本机500梯度池超时仍作为容量限制保留；Day29 的服务边界、库存本地接口与 v1 契约已通过本机定向验收和 CI 两轮完整回归，证据见 [Day29 进度](docs/progress/day-29.md)。Day30 的独立库存进程、权限隔离与迁移演练已通过本机及 CI 两轮完整回归，见 [Day30 进度](docs/progress/day-30.md)。Day31 在隔离环境验收了远程库存 Saga 和实际订单路径切换，本机及 CI 两轮完整回归均通过，见 [Day31 进度](docs/progress/day-31.md)。第一周人工学习验收与v0.1标记仍待完成。旧版本手册保留其生成时的代码快照，不随新功能改写历史。

Day32 的同机 Nacos 发现、Feign 调用和库存命令恢复见 [运行说明](docs/runbooks/day32-discovery.md)及[实测进度](docs/progress/day-32.md)。

第五周的服务图、事务边界和拆分复盘见 [Day35 进度](docs/progress/day-35.md)与 [工程 v0.5 说明](docs/releases/v0.5-engineering.md)。

活动时间、每用户限购和持久受理号见 [Day36 进度](docs/progress/day-36.md)及 [接口说明](docs/runbooks/day36-flash-sale-attempts.md)。

按受理号执行的 Redis Lua 入场控制见 [Day37 进度](docs/progress/day-37.md)及 [入场运行说明](docs/runbooks/day37-lua-admission.md)。

秒杀异步成单的持久提交、MQ 消费与结果查询见 [Day38 进度](docs/progress/day-38.md)及 [运行说明](docs/runbooks/day38-async-flash-sale-orders.md)。

预扣中断恢复、可靠 checkout 和确认后的幂等回补见 [Day39 进度](docs/progress/day-39.md)及 [运行说明](docs/runbooks/day39-flash-sale-recovery.md)。Redis 丢失后的持久暂停、对账和新 epoch 重建见 [Day40 进度](docs/progress/day-40.md)及 [运行说明](docs/runbooks/day40-redis-rebuild.md)。

秒杀入口并发保护、持久积压背压及真实分档数据见 [Day41 进度](docs/progress/day-41.md)、[运行说明](docs/runbooks/day41-flash-sale-load.md)和[本机实测表格](docs/reports/day41/local/load-report.md)。报告区分受理、库存确认成单、预期拒绝、系统错误与未决结果。

第六周 Lua 状态、原号恢复、确认后回补与新 epoch 的故障窗口见 [Day42 复盘](docs/architecture/week6-flash-sale-correctness.md)、[反例复现](docs/runbooks/day42-review.md)及[工程 v0.6 说明](docs/releases/v0.6-engineering.md)。实际验收和版本发布状态以 [Day42 进度](docs/progress/day-42.md)为准。

可选观测 profile 的独立回环诊断口、低基数指标、HTTP/MQ 请求号关联及真实 Prometheus/Grafana 查询见 [Day43 运行说明](docs/runbooks/day43-observability.md)与[验收记录](docs/progress/day-43.md)。它提供故障证据，不替代库存/资金对账，也不构成生产容量认证。

真实 MySQL 的 RC/RR 双事务、主键锁等待、订单读取计划与查询次数实验见 [Day44 运行说明](docs/runbooks/day44-sql-mvcc.md)及[验证记录](docs/progress/day-44.md)。夹具只验证 SQL/读取模型；EXPLAIN 与单次诊断不作为生产容量或优化收益。

已有退款扫描 SQL 的 V27 索引、固定数据前后样本及写入代价见 [Day45 运行说明](docs/runbooks/day45-refund-query.md)和[实测记录](docs/progress/day-45.md)。迁移须显式执行；人工稀疏队列实验不代表生产容量。
