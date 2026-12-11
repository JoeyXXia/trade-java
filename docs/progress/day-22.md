# Day22：RocketMQ 普通事件传输

最新状态（2026-12-11）：工程与必要真实容器验收已完成。修正测试fixture路由就绪竞争后，Actions48732604360绑定cd39ebf两轮全量通过；旧失败、原生诊断和本机镜像拉取限制均保留，详见末节。Day23未开始。

2026-12-10（上海），起点27aab7e，已fetch核对origin/main相同。Day1–21工程交付依据既有报告；本日只做Day22，不按日期或触发次数加号。已重读三份planning、Day1约束、Day21报告、pom、应用配置、锁定镜像及既有中间件探针。原.gitignore、docs/handbook、scripts/build_handbook.py不归本日提交，历史PDF不动。

## 当前实现、最小方案与审查分组

现有Trade订单/库存/券/支付/退款/履约事务与本地Outbox，独立provider数据边界；Day1只有可选MQ原生探针，业务尚无传输适配。复用5.3.1镜像/Java原生客户端，不引入Proxy、新starter或Cloud框架，不改数据库迁移/业务状态机。

三组独立审查：① deploy/mq/compose.yml、broker.conf和CI配置检查，独立NameServer/Broker、仅回环端口、显式topic/group、不自动清卷；② Trade pom、messaging/RocketMqTransport.java、MessagingConfiguration.java、application-messaging.yml，显式profile、普通发送、LitePull消费者工厂和路由健康；③ RocketMqTransportIT.java、运行手册、本报告与原始日志，真实Broker收发/位点/断连负例。消费工厂无自动消费线程入口，业务relay/Inbox留给后续Day。

五个可观察条件：默认服务无MQ仍启动且health正常；显式topic/group能读回相同key/正文和queue offset；poll不提交，未确认消息可重读，显式提交后的新消费者从下一位点恢复；无效输入与不可达NameServer抛异常；启动不自动发业务消息，Compose实际进程/路由就绪可检查。

最可能失败边界：Broker通告地址/端口宿主不可达；把SDK start/路由缓存/SEND_OK误当落盘或业务成功；位点跳过失败消息；Assign模式重叠分配；超时后误用新事件ID重试。没有跨队列顺序、exactly-once、生产HA或性能承诺。

## 实际执行与失败修正

命令在[运行手册](../runbooks/day22-messaging.md)。日志在[day22](../reports/day22/)。首次普通沙箱运行在provider原有HTTP测试因Permission denied: connect失败（targeted-sandbox-failure.txt），Trade未执行；不是MQ成功。允许本地连接后发现新IT的Transferable包名不对（targeted-compile-failure.txt），修正为org.testcontainers.images.builder.Transferable，没有升级依赖或跳过断言。其后真实定向运行进行中。

既有回归于16:22:53 BUILD SUCCESS，用时9分38秒，Trade94项IT/provider8项IT、0失败/错误/跳过。实际命令是 `-Pintegration '-Dit.test=!RocketMqTransportIT' verify`；负向筛选覆盖默认includes，Failsafe也运行了Trade5项/provider2项普通测试，日志总数99/10；普通阶段另跑7项，不能把重复执行增加为新用例。仅新MQ IT未纳入这一轮。库存100/200/500并发实测reserved25/50/78，200与500的POOL_TIMEOUT为70/402，释放均核对完成；这不是吞吐或容量达标证明。依赖树离线导出成功（dependencies.txt），MQ5.3.1/Netty4.1.135.Final由既有版本管理约束。

Docker Linux29.9.3可用，但首次锁定镜像拉取多个大层持续缓慢，随后数分钟无层进度。16:23只终止本轮Maven/Compose拉取客户端，保存targeted-pull-stalled.txt、compose-pull-stalled.txt；Compose单路重试仍无进展，保存compose-pull-retry-stalled.txt，改用单个docker pull同一索引摘要（image-pull.txt），未改镜像源、引擎配置或他人容器。该过程不是Broker收发成功。

为区分代码问题与下载问题，复用Day1已安装的5.3.1原生发行包，在独立39876/30911端口和.tools/day22-native数据目录启动NameServer/Broker，没有运行整个Day1脚本或Nacos。用临时Java runner编译并调用最新RocketMqTransportIT的两段断言（不是JUnit运行，也不是容器验收），显式建1队列topic/group后通过，见native-probe.txt：相同key/正文offset0；未确认的新消费者重读成功；commit后独立直接查Broker位点1且新消费者空读；startupEmpty=true，offlineSend=exception，invalidInput=rejected。Spring messaging配置与路由健康UP同时通过。原生进程仅用于本轮诊断，结束时核对PID/启动时间后停止。

CI新增独立MQ Compose实际启动检查：显式建topic/group、检查通告路由和宿主TCP端口，退出时down保留卷；后续默认两轮全量IT自动包含RocketMqTransportIT，不用原生诊断替代容器。代码已有真实引擎诊断和既有回归证据，提交后继续核对远程必要验收；本日容器验收当前待完成，不把文件存在或native成功视为Day完成。

## 语义与保留限制

首轮远程[Actions48505463925](https://github.com/JoeyXXia/trade-java/actions/runs/48505463925)绑定d01544a：checks通过；integration在MQ Compose部署失败，后续两轮IT未执行。镜像实际已拉取，NameServer启动，但Broker退出。归档ci-deployment-failure.txt来自artifact16382542680；stdout只显示ScheduleMessageService.configFilePath在shutdown阶段NPE，尚不能确定初始化根因。继续补取Broker/store文件日志和只读目录权限事实，不凭搜索结果断言权限问题或放宽到777。原生通过不覆盖此失败，Day22仍待容器验收。

诊断提交14528e8对应[Actions48506500820](https://github.com/JoeyXXia/trade-java/actions/runs/48506500820)再次checks成功/Compose失败，未执行IT；job149014201824实际输出UID3000、store目录root:root/0755/store-not-writable，broker.log明确FileNotFoundException: /home/rocketmq/store/lock (Permission denied)，后续shutdown NPE为次生异常。最小修正为同镜像broker-init一次性初始化本项目卷顶层3000:3000/0750，禁网络/只读根文件系统，Broker等待成功但仍以普通用户运行；不递归改数据、不删卷、不用777。修正后继续真实验收。

修正358200c对应[Actions48507492353](https://github.com/JoeyXXia/trade-java/actions/runs/48507492353)：checks成功，真实Linux Docker Compose部署步骤成功，UID3000可写卷，Broker boot success，显式topic/group、127.0.0.1:10911通告路由和宿主TCP检查全部通过，清理down未删卷。启动就绪前第一次管理调用连接失败，既有有界就绪循环随后成功，不是重跑业务测试。其后bootstrap对同一锁定Maven3.9.11官方zip连续三次wget失败（间隔3秒），integration失败、IT尚未执行，见ci-compose-and-bootstrap.json。连接器请求只重跑失败job返回403 Resource not accessible by integration；没有因此更改账号、提取凭据或增加空提交。此处补录真实部署成功与下载失败后正常提交，继续下一轮必要验收；不改Maven版本、校验和或测试断言。

本机单独docker pull客户端约21分钟没有层进度后已取消，image-pull.txt记录中断，不声称本机容器通过。真实Compose成功证据来自上述远程Linux引擎；原生进程已核对停止。早期raw日志保留原空白，git diff --check对源代码/文档检查，未篡改stdout来消除空白提示。

普通生产者同步发送、SDK自动发送重试0次、上限60KiB正文；稳定key由调用方提供，不能依赖MQ key去重。DefaultLitePullConsumer的Assign模型、autoCommit=false；业务成功后提交下一位点，持久化RPC后由新客户端直接读取Broker验证。Route健康仅元数据，ACK仅Broker接受；ASYNC_FLUSH单机不等于磁盘同步或副本仲裁。消费业务幂等和投递租约未实现。

Day10/20本机连接池超时/释放失败、前端历史中危审计、扫描公平性/读超时、过期券EXPIRED及Outbox统一版本字段缺口仍保留；Day23接relay前必须审查事件契约，不能借本日MQ通过宣称已修复。个人学习复现、v0.1仍待本人完成；v0.2/v0.3不移动。

## 本轮最终状态：Day22未完成，停留本日

补录提交6ac3f35对应[Actions48509702462](https://github.com/JoeyXXia/trade-java/actions/runs/48509702462)，公开Actions页面明确completed/failure并绑定该SHA。checks job149024525380成功；integration job149025214320在“Run real integration tests twice”步骤exit1，页面显示5分58秒。没有读到失败堆栈、实际测试数量或两轮结果，不能猜测是MQ代码、环境还是旧用例失败，不能把本机旧回归数代入这个run，更不能标Day22完成。

真实阻碍：GitHub连接器持续Transport send error，公共API共享出口rate limit；浏览器只读打开Actions及绑定超时，未进行业务浏览器验收。最后只读HTTP获取公开Actions/运行/job页面成功，核对了失败步骤，但job正文提示Sign in to view logs。未提取或上传凭据，也未擅自更改用户代理/网络/权限。证据ci-latest-failure.json；公开HTML临时存于.tools，不提交其中不必要的会话/页面信息。

已交付的事实仍有效：生产者/LitePull最小适配；真实原生Broker收发/未确认重读/提交位点诊断通过；本机既有94项Trade IT和8项provider IT通过；远程真实Compose部署在修正卷权限后通过。尚缺最新完整容器IT失败定位与修复、成功全量结果及最终远端核对。原生诊断进程与本轮拉取客户端已停止；原.gitignore、手册/PDF、其他项目均保留。下一轮必须先续查此run或恢复连接器/取得integration日志后修复并重验Day22，不推进Day23，不重复实现已验证部分。

## 2026-12-11 续做：路由就绪竞争

重新阅读planning三份计划、Day1约束、当前适配与IT、既有证据；fetch核对本地/远端仍为3ffa124，没有同Day在途变更。原.gitignore及本地手册保留。连接器恢复后读到原job149025214320，以及最新[Actions48518459222](https://github.com/JoeyXXia/trade-java/actions/runs/48518459222)（3ffa124）的job149055372354日志，两个run均实际Trade96项、0失败/1错误/0跳过，第一轮失败后第二轮未执行。MQ负例通过，正例在RocketMqTransportIT:87即时routeCount失败，cause明确NameServer CODE17/No topic route info；不是推测、卷权限或业务断言失败。见resume-route-failure.json。之前“数量未知”保留为当时读取限制，现补上实际事实。

现有实现仍是5.3.1原生生产者/LitePull和独立Compose，无relay/Inbox。最小方案分两组：测试fixture修正；报告与运行/计划入口补录。涉及RocketMqTransportIT.java、day-22.md、day22-messaging.md、README与每日计划入口、docs/reports/day22本轮证据。生产适配、依赖、状态机、迁移不改。

四项可观察验收：NameServer路由可见后才开始用例；原有key/正文/offset断言不放宽；poll不确认/新消费者重读及commit后新消费者续读仍成立；两轮全量真实容器结果成功。主要边界是管理RPC成功不等于路由同步可见。BeforeAll新增独立生产者仅查元数据，45秒轮询预算、200ms间隔，未就绪最终抛AssertionError并保留最后MQClientException；单次SDK请求可能跨过预算，不宣称严格墙钟45秒。无固定长睡眠、发送重试、消息写入或业务测试重跑。就绪探针关闭后，用例仍新建独立producer/client，不能靠探针缓存替代真实路由。

本轮验收进行中，只有实际通过后补录完成；原始失败及本机环境限制继续保留。

本地 `. ./scripts/env.ps1`、设置既有MAVEN_USER_HOME后执行 `./mvnw.cmd -B -ntp verify`，14:57:06（上海）BUILD SUCCESS、46.991秒；provider2项/Trade5项普通及HTTP测试，零失败/错误/跳过，见resume-unit.txt。这是本轮编译/普通验证，不是容器结果。修正[b2e92ea](https://github.com/JoeyXXia/trade-java/commit/b2e92ea)、诊断报告[cd39ebf](https://github.com/JoeyXXia/trade-java/commit/cd39ebf)已正常推送；[Actions48732604360](https://github.com/JoeyXXia/trade-java/actions/runs/48732604360)绑定cd39ebf61a5ec2e81ca886b73238c4d3e37ed6f1，提交时普通checks/真实Compose/Maven引导成功，全量测试仍执行中，当时未提前声明通过。

## Day22最终验收完成（2026-12-11）

上述[Actions48732604360](https://github.com/JoeyXXia/trade-java/actions/runs/48732604360)已completed/success，15:12:56（上海）更新；raw API核对head_sha=cd39ebf61a5ec2e81ca886b73238c4d3e37ed6f1，checks job149805310604与integration job149805702700均成功。逐行核对后归档[resume-container-acceptance.json](../reports/day22/resume-container-acceptance.json)，不以绿色图标替代实际数量。

每轮真实Linux Docker全量均为provider8项IT、Trade96项IT（原94+MQ2），0失败/错误/跳过；两轮BUILD SUCCESS，用时6分07秒、5分17秒。这是两次完整执行，不是新增192个Trade用例，也不是性能指标。每轮均有READY queues=1，topic/group/key正确、offset0/committed1、replay=true/startupEmpty=true，断连异常及无效输入拒绝事实；新消费者未确认重读、提交后空读断言通过。默认服务无MQ仍健康的普通/HTTP测试及CI前端测试/构建/high审计门槛亦通过；不声明零漏洞。

独立Compose真实启动、卷初始化后UID3000可写、显式topic/group、回环通告路由/宿主端口以及退出down步骤同样成功。修复范围仅22行测试fixture：等待真实NameServer路由，不重跑业务断言、不发就绪探测业务消息、不修改生产适配/依赖/迁移/前端。之前两个CODE17失败、卷权限失败、Maven下载失败及临时查询阻碍均保留；本机尚无MQ容器成功记录，远程真实Linux引擎完成本次必要容器验收，不冒称Windows本机或新浏览器E2E。

Day22工程与必要验收现已完成。结项补录只更新文档和证据，后续补录提交可能触发新CI，不称本run验证了补录SHA。下一轮核对仓库/在途工作后才可选Day23；relay接入前审查Outbox统一版本字段，其他历史限制和个人学习清单独立保留；v0.2/v0.3及历史PDF不动。
