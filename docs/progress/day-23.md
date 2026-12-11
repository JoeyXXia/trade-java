# Day23：事务 Outbox 发布与崩溃重投

最新状态（2026-12-11）：Day23工程与必要验收已完成。本机最终完整一次及远程完整两轮，均Trade106项/provider8项IT、0失败/错误/跳过；旧失败及边界保留，详见末节。Day24未开始。

2026-12-11上海，基线9bcf2b5。已fetch核对origin/main相同；结项补录对应Actions48734879161也completed/success。Day1–22工程与必要验收已有证据，没有同Day在途工作。读取planning三份计划、适用约束、Outbox六种事件生产路径及迁移、Day22传输/真实日志后选Day23。原.gitignore、docs/handbook、scripts/build_handbook.py及历史PDF保留，不做Day24/25。

## 当前实现、最小方案与审查分组

已有业务同事务写trade_outbox，但仅PENDING，固定退款version3、履约缺version及退货aggregateId不同，尚无relay。最小改动三组：① V15显式迁移及OutboxEvents，统一现有六种事件的订单聚合/事件序号，接入OrderService、PaymentSettlement、RefundStore、Fulfillment、ReturnReceipts；② OutboxStore/OutboxRelay/OutboxConfiguration，短事务领取、有效租约token、事务外同步发送、确认/重试和显式三profile调度；③ OutboxDatabaseFixture、OutboxStoreIT、OutboxRelayIT，真实MySQL+Broker验收、运行手册、报告与入口。没有依赖升级、新服务框架、消费端、Inbox或自动清理。

五项可观察验收：业务/序号/事件回滚一致且未提交不可领取；并发领取互斥、租约过期恢复且旧token不能标记/退回；真实失败发送保留原ID并退避；真实SEND_OK后标记前崩溃注入保留SENDING，过期后同ID/body重投，观察两条消息；有效确认后SENT，后续批次不再领取。最可能失败边界为把Broker确认当业务成功、用新事件ID重试、网络期间持有SQL锁、过期持有者覆盖新owner，以及历史payload版本不一致。

## 实现与契约审查

V15补event_version/aggregate_version、租约/尝试/下次重试/SENT时间及索引、唯一订单序号与状态约束。只有业务事务能调用统一append；六个现有事件类型共享同订单序号，原业务细节保留，schemaVersion仍1。这是第一次发布前对旧PENDING信封的显式规范化，不改eventId，不冒称已有消费者兼容或能重建真实历史提交顺序。历史按created_at/event_id确定性排序，Return改为ORDER聚合；当前新事件由订单行锁分配序号，回滚不留版本递增。

claim是READ_COMMITTED/REQUIRES_NEW短事务和FOR UPDATE SKIP LOCKED，租约/重试由数据库UTC时钟裁决。发送前与标记时均检查有效token；send在事务外且runBatch拒绝业务事务上下文。只有Broker SEND_OK后才尝试CAS标SENT，未知结果/失去租约允许重复。失败仍用原行/原eventId/body退避，异常只存类名；无租约续期、消费者副作用或去重承诺。详见[运行手册](../runbooks/day23-outbox.md)。

## 本轮验证过程（按发生顺序保留）

`. ./scripts/env.ps1`并使用既有MAVEN_USER_HOME后，`./mvnw.cmd -B -ntp verify`首轮30.380秒BUILD SUCCESS，实际日志unit.txt。其后代码补充了发送前持有权检查及启动迁移列校验，最终以最新构建的真实结果为准。

`./mvnw.cmd -B -ntp -Pintegration '-Dit.test=OutboxStoreIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify`，16:08:06（上海）BUILD SUCCESS、59.192秒，Store6项IT及普通provider2/Trade5项通过，0失败/错误/跳过；store-it.txt保留。真实MySQL从V14插入六种旧PENDING后升级，并核对统一版本/聚合；回滚、并发序号、领取互斥、实际过期后旧token fencing、未提交不可见均通过。这一轮使用了迁移初稿的显式临时表，不能当作后续低权限迁移修正版已验收。

本机拉取同一锁定MQ5.3.1镜像成功，mq-image-pull.txt实际Digest=d2b231c1b9204129e4f4dd65ec1521c81b8d6826e5f1fe8daa521dab0db5bf16；未换源或改引擎设置。这不等于已经收发成功，后续由真实Relay IT验证。

先执行 `-Pintegration '-Dit.test=*IT,!RocketMqTransportIT,!OutboxRelayIT' verify`，明确分开MQ，不冒充全量。该构建已复制迁移初稿到target，受限trade_migrator在MySqlMigrationIT实际因V15第13行CREATE TEMPORARY TABLE报1044/42000 Access denied（non-mq-integration.txt）。此前静态授权审查已发现账户没有额外临时表权限，因此源码已改为窗口派生表UPDATE及NO_MERGE，不扩大权限；运行中旧classpath不会随源码变化。确认旧构建错误后中止本轮进程，保留部分日志，不统计100项全通过、不把中止记为成功。

随后 `./mvnw.cmd -B -ntp -Pintegration verify` 重新编译并复制修正版迁移，包含全部真实MySQL/Redis/provider/RocketMQ类（full-integration.txt），结果见下文。测试期间不并行写同一Maven构建/报告目录。只有必要远程实际通过后才补录完成与最终提交。

该全量构建已实际通过受限账户MySqlMigrationIT（6项），以及真实MySQL+Broker的崩溃后重投（两条同ID/body、不同offset，最终SENT、发送事务外/SQL行锁已释放）和坏信封拦截。不过重试用例在“立即不可领取”断言失败：原测试先关闭离线producer，关闭后才检查2秒退避，实际用例3.360秒时窗口已跨过；源码将该断言移到关闭之前，保留断言和生产退避值不变。失败原日志保留，不把此轮全量标成功。

同一构建启动后，又补上实际Spring三profile守卫及Scheduled发送入口测试，用于验证运行接线，不提前实现新业务。该编译快照的Relay类只有3项，后续最新定向构建应为4项；数量按实际运行分别记录，不冒称旧快照执行了新增调度用例。后续T08仅指发布/重投部分，重复消费无业务副作用仍需Day24。

本机全量最终于16:27:35结束，11分05秒，Trade105项、1失败/0错误/0跳过；唯一失败为上述退避检查时序，其余104项通过，provider8项IT通过。该轮明确BUILD FAILURE，包含成功的低权限迁移修正和真实Broker崩溃重投，但不是全量绿灯。

修正清理时序后，执行 `./mvnw.cmd -B -ntp -Pintegration '-Dit.test=OutboxRelayIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify`，16:30:16（上海）BUILD SUCCESS、1分16秒，Relay4项IT（新调度用例在内）和普通provider2/Trade5项，均0失败/错误/跳过，见relay-it.txt。真实事实：退避期间立即领取被拒，随后同ID收到MQ消息并SENT/attempts2；Broker接受后标记前Error保留SENDING，真实过期后同ID/body第二次送达、不同offset、最终SENT；SQL行锁已释放/发送不在业务事务中；坏信封senderCalls0并保留PENDING；缺profile不创建relay，三profile实际Scheduled发送一次并确认SENT。没有修改生产退避值或放宽断言来消除失败。

本机全量快照105项与后续定向4项不可相加为新增用例；最终源码增加Store6+Relay4共10项，新全量应由实际运行核对。接下来仅创建归属本日的三组提交并推送，继续核对远程完整结果，不提前标Day23完成。

## 保留边界与待办

崩溃用例为真实send返回后注入Error，模拟进程死亡窗口，不声称真的kill JVM/机器；断连用例使用不可达真实NameServer，不用mock/H2替代Broker关键验收。Store类只证明SQL/事务约束；MQ消息观察只由Relay类提供。两次或多次发布是预期至少一次语义，Inbox与业务去重属于Day24，本日未实现。

全程网络截止/扫描公平性、生产HA/性能、有限重试/DLQ、旧券EXPIRED及Day10/20连接池超时/释放失败限制保留，不填未测数据。Outbox统一版本缺口本日按契约修正，不能顺带声称其他缺口已修复。v0.2/v0.3不移动，本人学习复现/v0.1仍独立待完成。上文为验证过程中的未完成状态，最终结论见下节；Day24未开始，历史PDF及其他项目不改。

## 最终完整验收与交付（2026-12-11）

契约/迁移[0368676](https://github.com/JoeyXXia/trade-java/commit/0368676)、租约发布[e6ff2a4](https://github.com/JoeyXXia/trade-java/commit/e6ff2a4)、真实测试及过程报告[0d0a862](https://github.com/JoeyXXia/trade-java/commit/0d0a862)已正常推送。后续仅收尾文档/证据，不改代码。

[Actions48745955013](https://github.com/JoeyXXia/trade-java/actions/runs/48745955013) raw API核对head_sha=0d0a8621709d55be2ffbbf177fff28c7dff3ba06，completed/success，16:50:12（上海）更新；checks job149849476293、integration job149850431693均成功。真实Linux Docker Compose、Maven引导、普通/HTTP测试、前端测试/构建/high审计门槛通过，不声明零漏洞。integration日志实际两轮每轮Trade106项（原96+Store6+Relay4）、provider8项IT，0失败/错误/跳过、BUILD SUCCESS，用时6分59秒、6分23秒，见[github-actions.json](../reports/day23/github-actions.json)。重复执行不算新增212个Trade用例。

最终源码另在本机执行完整 `-Pintegration verify`，16:53:43（上海）BUILD SUCCESS，11分19秒，Trade106项/provider8项IT、0失败/错误/跳过，普通provider2/Trade5项亦通过，见final-full-integration.txt及[local-verification.json](../reports/day23/local-verification.json)。这是最新完整一次，不用旧105项失败快照或4项定向拼接冒充；本机Docker Linux真实MySQL/Redis/provider/NameServer/Broker均实际参与，镜像摘要未改。Day22的本机镜像拉取阻碍在本日已解除并形成真实容器证据，旧报告保留其当时状态。

三次完整运行均实际出现：旧六事件V14→V15规范化，事务/版本/事件回滚，未提交不可领取，六类统一序号，并发领取/过期恢复/旧token拒绝；断连后退避同ID最终收到；真实发送后标记前注入Error，SENDING过期恢复后读到两条同ID/body且不同offset，最终SENT；发送不持业务事务/SQL锁；坏信封不送出；实际三profile Scheduled发送成功。没有用mock/H2或静默跳过代替引擎，没有添加今天不用的服务/框架，没有改变生产退避值来消除测试失败。

两个本机早期失败（临时表权限、清理后检查退避）及中止构建的日志全部保留，不以成功覆盖。日志中原有关闭测试库后后台任务的连接错误与JUnit错误计数分开，不能用日志ERROR行数作成功数量。发布/重投部分验收已满足Day23，Inbox和消费侧业务幂等仍属于Day24；有限重试/DLQ/顺序处理仍后续，本日无生产容量/HA/真正kill JVM或新浏览器E2E声明。

Day23工程与必要验收完成。结项补录提交可能触发新CI，不冒称该补录SHA为上述run验证对象。下一轮核对仓库/在途工作后才可选Day24；原.gitignore、本地手册和历史PDF、其他项目均未归入本日修改，v0.2/v0.3不动，个人学习复现仍独立保留。
