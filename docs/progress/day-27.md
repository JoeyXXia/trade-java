# Day27：消息故障窗口（进行中）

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
