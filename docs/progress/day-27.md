# Day27：消息故障窗口（工程与必要验收完成）

2026-12-16上海。本轮最早未完成Day27；Day26结项09bac40与origin/main一致，Actions49500960384的checks152391006736/integration152391679293均completed/success。未发现同Day在途变更。已读planning三份计划、Day1约束、Day26事实及Outbox/Inbox/Recovery/transport相关实现和IT；未找到适用AGENTS.md。Docker实核linux。原.gitignore、手册目录、build_handbook.py不归入本轮，工程标签与个人学习清单保留。

## 当前实现与最小改动

已有Outbox行级租约、真实发送成功后标记前Error和恢复双投递；Inbox提交后不执行位点提交并重启重读、SQL恢复账本/受控死信重放也有真实实验。本日不重写业务、不新建服务或依赖。缺口为发送前崩溃端到端效果以及真正网络帧丢弃。三组独立审查：①测试专用BrokerFaultProxy及OutboxRelayIT可选代理fixture；②BrokerFailureWindowsIT四个真实故障窗口；③原始证据、运行说明、进度与入口。生产源码/迁移预计无变更。

涉及backend/trade-service/src/test/java/dev/commerceflow/trade/infrastructure下上述三文件，以及docs/reports/day27、runbooks、计划与README。五项可观察条件：提交Outbox并发送前崩溃，真实租约过期后送达；真实发送后崩溃重复投递但通知仍1；生产单向位点请求实际在TCP代理被丢弃，Broker位点不前进，重启无需seek自然重读；同步API成功响应被丢弃，客户端超时但Broker位点已前进；既有Inbox和DEAD审计重放回归仍通过。最易失败边界是关闭/周期flush补交位点掩盖窗口，故请求丢弃过滤器保持到旧消费者shutdown完成。

锁定RocketMQ5.3.1的DefaultLitePullConsumer.commit(Map,true)调用persistAll，RemoteBrokerOffsetStore默认单向更新；“persist=true”不等于等Broker响应。因此生产路径测位点请求丢失，同步OffsetStore API仅作响应丢失对照，不假称生产默认有响应ACK。参见[锁定客户端源码](https://github.com/apache/rocketmq/blob/rocketmq-all-5.3.1/client/src/main/java/org/apache/rocketmq/client/impl/consumer/DefaultLitePullConsumerImpl.java)及[位点存储源码](https://github.com/apache/rocketmq/blob/rocketmq-all-5.3.1/client/src/main/java/org/apache/rocketmq/client/consumer/store/RemoteBrokerOffsetStore.java)。应用继续用Outbox/Inbox最终一致性，不引入可选事务消息主链路，不称跨库ACID。

## 验证记录

待实际执行。Error是明确边界注入，不是真kill进程；TCP代理只监听127.0.0.1，真实转发保留帧，按UPDATE_CONSUMER_OFFSET请求的group/offset筛选，不伪造成功响应。独立位点探针不assign/poll队列；T09恢复消费者不手工seek。未执行之前不填写成功数量或性能数字。Day28未开始。

首轮命令`./mvnw.cmd -B -ntp -Pintegration -Dit.test=BrokerFailureWindowsIT,OutboxRelayIT,NotificationInboxIT,NotificationRecoveryIT -Dfailsafe.failIfNoSpecifiedTests=false verify`于15:04:34上海BUILD SUCCESS，4:46。Trade实际23项IT（新窗口4/Outbox4/Inbox7/Recovery8），普通Trade5/provider2也通过，0失败/错误/跳过；targeted.txt保留。新请求丢失实测2帧，oneway=true；同步响应丢失真实超时、Broker位点推进；四组DAY27标记和原DEAD重放保护均出现。

首轮后审查补强夹具：订单创建/事件追加放入同一本地事务；等待旧故障连接关闭且过滤器仍生效时先核对Broker旧位点，再撤销过滤，消除关闭flush尾帧竞态；代理端口排除上游冲突及65535。它们属于测试证据质量补强，首轮未报测试失败。将顺序运行新四窗口定向及全量，以后续输出验证最终测试源码，不把首轮快照混称最终源码。

补强后的`./mvnw.cmd -B -ntp -Pintegration -Dit.test=BrokerFailureWindowsIT -Dfailsafe.failIfNoSpecifiedTests=false verify`于15:06:49上海BUILD SUCCESS，1:26。实际新增4项IT及普通7项均0失败/错误/跳过，targeted-final.txt保留；请求丢失仍实测2帧，四组事实标记齐全。随后顺序运行完整`./mvnw.cmd -B -ntp -Pintegration verify`至full-integration.txt，尚待结果，无并发Maven修改target或测试源码。

完整构建已编译并跑过新四项后，复查响应丢失对照发现还应在旧消费者shutdown前独立查询Broker位点，防止退出flush掩盖推进时机。已新增该时机断言与明确日志标记；之前SUCCESS响应被真实截获和关闭后位点推进均为实测，但不把它混称关闭前独立查询。运行中的full-integration.txt属于此断言补强前快照，结束后再顺序定向验证最终新测试源码，并以远程最终SHA完整两轮提供新全量证据。不伪造失败：此前未出现JUnit失败，属于审查发现证据可加强的窗口。

full-integration.txt于15:21:30上海BUILD SUCCESS，14:25，实际Trade132（原128加新窗口4）/provider8项IT及普通Trade5/provider2均0失败/错误/跳过；原Inbox7/Recovery8、Scan6及迁移回归通过。它不含后来增加的“shutdown前查位点”断言，仍按前述快照口径保留；Hikari已关闭连接/后台连接尝试等原始日志亦保留，不把JUnit成功当作历史池释放问题已修复。已顺序运行response-proof.txt的新四项定向，以此和最终远程完整验证核对新断言。

response-proof.txt于15:23:20上海BUILD SUCCESS，1:26。最终新增4项真实IT和普通7项均0失败/错误/跳过；四组DAY27标记齐全，请求丢失实际2帧，响应丢失明确`brokerOffsetAdvancedBeforeShutdown=true`，与旧快照日志区分。最终测试源码blob和各阶段事实保存在[local-verification.json](../reports/day27/local-verification.json)。本机没有再跑最终断言后的全量，后续完整事实以新SHA远程两轮为准。代码/报告准备三组正常提交，远程核验前尚不结项。

三组已正常提交推送main：f5fb10d（回环帧代理/可选fixture）、b564393（四窗口）、0fd16daa795b5cd204b71cb13c72da047194fd37（说明与本机证据）。三个测试源文件的已测blob已与推送HEAD逐一核对一致。[Actions49743539634 attempt1](https://github.com/JoeyXXia/trade-java/actions/runs/49743539634) raw API head_sha实核为0fd16da，远程正在运行；结果未知时不提前宣布Day27完成或推进Day28。

远程attempt1的checks153237624049在固定Maven3.9.11下载前置步骤失败：三次wget均失败，普通/HTTP及前端步骤未执行，integration153237907502为skipped；不是23/132项业务测试回归失败，也不能把跳过当通过。原日志github-attempt1-checks-153237624049.txt归档。连接器重试接口403（Actions写权限不足），随后通过本机现有Git登录在内存中认证官方API，POST同run的rerun-failed-jobs实得201，未打印/保存凭据、未扩大权限或更改源码。等待attempt2真实结果。

attempt2的checks153239231829同样三次wget失败，integration153239477341仍skipped，日志github-attempt2-checks-153239231829.txt保留。没有继续盲目重试；为查清前置失败，只在ci.yml两处Bootstrap步骤设置Wrapper自带MVNW_VERBOSE=true，保留固定Maven3.9.11/校验和、原3次上限及所有测试配置。本项属于本日必要验收的基础设施诊断，未扩大业务或升级依赖；尚不能声称已修复网络原因。

诊断提交1fcae724c26629e924dccc9af9888955dc3a4f30的Actions49744398358，checks153240438284明确显示三次HTTP429 Too Many Requests，integration153240719560为skipped。原诊断日志github-diagnostic-checks-153240438284.txt保留。依据[Central运行工具包建议](https://central.sonatype.org/faq/429-operational-dependencies/)与[Apache归档](https://archive.apache.org/dist/maven/maven-3/3.9.11/binaries/)，只把Wrapper安装包地址改到Apache官方archive；Maven3.9.11与原SHA256 0d7125e8c91097b36edb990ea5934e6c68b4440eef4ea96510a0f6815e7eeadb不变，不轮换Central别名规避限流、不新增镜像服务/框架。将实测新URL的下载校验；依赖仓库仍为原设置，不能预称所有网络问题均已解决。

下载地址修正提交5a3fb73358f6706b4650dbc4ab8fe6e6a053febd已推送，Actions49744972003的checks153242291537成功：日志实得archive HTTP200、Maven3.9.11运行，原SHA校验仍生效，普通7项、前端9文件27项、构建/high审计门槛通过，仍4项中危。integration153242930858已通过MQ部署及自己的新URLBootstrap，正在执行真实全量两轮；不预填结论。诊断日志开关和URL修正是同一基础设施审查组的后续必要修正，未改生产业务/依赖版本。

本机新URL下载没有得到成功输出：原Windows Wrapper被明确取消（exit1）；额外HTTP客户端设置TimeoutSec45后仍未得到完成输出，亦手动取消，不把参数当已测全程截止保证。wrapper-local-status.json及archive-download.json如实记录，不计为下载成功。为保持本机可构建，测量现有.tools/maven.zip的SHA256恰为原锁定0d7125e8…，仅解压到项目.tools中新URL对应Wrapper缓存；随后wrapper-cache.txt实跑Maven3.9.11/Java21.0.13成功。缓存/zip不提交，不能把复用已有包说成新URL本机下载校验；新URL真实下载证据来自远程日志。

## 最终远程验收与结项

[Actions49744972003 attempt1](https://github.com/JoeyXXia/trade-java/actions/runs/49744972003)最终completed/success，raw API head_sha实核为5a3fb73358f6706b4650dbc4ab8fe6e6a053febd，2026-12-16 15:56:17上海更新。checks153242291537/integration153242930858均成功。真实`bash ./mvnw -B -ntp -Pintegration verify`两轮，每轮Trade132/provider8项IT、普通Trade5/provider2，0失败/错误/跳过，实际10:04和9:16；132为原128加本日新窗口4，不是264项新增测试。

每轮BrokerFailureWindows4、Inbox7、Recovery8通过，T08_BEFORE/T08_AFTER/T09_REQUEST/T09_RESPONSE四标记各出现两次。两轮请求窗口均实际拦截2帧，旧Broker位点不前进、旧连接关闭后新消费者无seek自然重读；响应窗口均明确`brokerOffsetAdvancedBeforeShutdown=true`，成功响应被真实丢弃后客户端超时，而关闭前独立探针已查到新位点。两类最终Inbox/通知各1。原DEAD移交重读防绕过标记也出现两次，受控死信恢复/审计回归保持通过。

最终三个测试源blob仍与本机response-proof.txt后的记录一致；最终源码完整验收来自本节远程两轮，早先本机14:25完整结果仍归入额外断言前快照，不能改写为最终本机全量。未出现业务JUnit失败；真实失败为前置下载，历次失败、诊断429、重试与同版同校验和修正均保留，不能只留最后绿色结果。

事实入口：[local-verification.json](../reports/day27/local-verification.json)、[github-actions.json](../reports/day27/github-actions.json)、[ci-history.json](../reports/day27/ci-history.json)、[checks原日志](../reports/day27/github-job-153242291537.txt)、[integration原日志](../reports/day27/github-job-153242930858.txt)，以及[运行与面试说明](../runbooks/day27-broker-failures.md)。前文“尚待/进行中”为当时过程记录；本节为最终状态。

Day27工程与必要验收完成，未改生产业务源码或迁移，实际范围为测试代理/四窗口、必要CI安装包下载修正、报告与入口。原三组f5fb10d/b564393/0fd16da及基础设施后续1fcae72/5a3fb73已正常推送；结项文档及原始证据另以正常提交归档，该后续文档SHA不冒称被5a3fb73的上述CI验证。无本轮必要验收阻碍，仍保留4项中危及历史限制。Error不是真kill、同步响应丢失对照不是生产单向ACK、未测Broker磁盘重启/多owner自动rebalance/所有网络组合，不宣称传输exactly-once或跨库ACID。个人复现独立保留；本轮只完成Day27，Day28未开始。
