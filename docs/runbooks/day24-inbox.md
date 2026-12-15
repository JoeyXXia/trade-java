# Day24：Inbox与站内通知

后续版本说明：Day25加入版本缺口、持久有限重试和SQL死信。当前inbox profile在失败记录成功提交后也可推进原MQ位点；最新迁移及失败处理请结合[Day25运行说明](day25-recovery.md)，下文保留Day24首次交付边界。

范围：消费Trade的六种现有ORDER事件，记录consumer+eventId唯一Inbox；ORDER_PAID生成PAYMENT_RECEIVED站内通知，以(order_id,kind)为业务唯一键。其余五种合法事件仅记处理账本，不更新订单状态。不发邮件/短信、无外部通知服务；尚无通知查询页面/API。消费与订单同属Trade数据库，不跨服务JOIN。

## 事务与身份

NotificationInbox拒绝外层业务事务，自己完成一个TransactionTemplate事务，返回后才允许调用方提交位点。Inbox插入/锁定、原正文SHA-256核对、通知写入同事务；并发相同事件由主键串行化，换eventId仍受通知业务唯一键约束。同eventId不同正文拒绝，不以RocketMQ msgId作为幂等键。稳定正文重投可重复处理，无额外通知。

先验证60KiB限制、稳定UUID与MQ key一致、schemaVersion整数1、ORDER聚合/字符串orderId与aggregateId一致、版本正整数、六种事件类型、时间与trace。通知收件人从本地订单buyer_id读取，不信任消息指定用户。事件是已发生事实，不要求订单当前仍未退款才通知原付款；没有用版本覆盖订单状态。

NotificationConsumer单一明确队列/单owner，pollOnce串行；按queueOffset处理，SQL返回后commit(queue,offset+1,true)。poll已推进内存位置，因此失败必须seek失败offset，并终止本批，不继续确认后面的消息。若seek本身失败则该owner停止后续poll，须排障后重启，不能继续消费并越过失败消息。SDK返回确认不等于永久网络成功；丢失/未知确认允许重读，数据库唯一键保护副作用。

默认应用不启动消费者。仅database+messaging+inbox同时启用才创建，独立于relay；group、broker、queue-id必须显式指定。当前Assign模式没有自动rebalance、分布式队列锁或双实例所有权检测；运维必须保证同group同队列只有一个owner。增队列时须明确分配，禁止两个实例重复负责同一队列。错误消息会阻塞该队列，有限重试/死信/乱序处理属于Day25；本日不把阻塞说成已解决。

## 启用与停用

先按既有数据库、身份、Day22 MQ手册设置环境、显式topic/group。停止旧Trade写入、备份并通过既有scripts/migrate-day2.ps1显式迁移到V16；应用不自动Flyway/seed/clean。V16创建notification_inbox与order_notification，没有演示数据或新的账号权限。

例：单队列本地Broker使用deploy/mq/broker.conf的commerceflow-local，topic和group须按Day22管理命令预建。下列参数是接线示例，数据库/JWT/MQ环境仍沿用既有配置；group值应与预建group一致。

```powershell
java -jar backend/trade-service/target/trade-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=database,messaging,inbox --commerceflow.inbox.group=CommerceFlowNotifications --commerceflow.inbox.broker=commerceflow-local --commerceflow.inbox.queue-id=0
```

需要同时发布则再显式加relay。固定延迟/初始延迟commerceflow.inbox.delay-ms默认1000ms，单次poll200ms。关闭Spring上下文会shutdown reader，不删除卷/表，不手工推进位点绕开错误消息。

只读观察：

```sql
SELECT consumer,COUNT(*) FROM notification_inbox GROUP BY consumer;
SELECT order_id,buyer_id,kind,created_at FROM order_notification ORDER BY id DESC LIMIT 20;
```

## 真实验证

```powershell
. ./scripts/env.ps1
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=NotificationInboxIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
./mvnw.cmd -B -ntp -Pintegration verify
```

测试复用现有真实Outbox MySQL/Broker fixture；独立test class拥有独立容器，迁移含V14历史数据到最新升级，不使用H2/mock替代。测试临时添加CHECK约束使通知DML失败，检查事务回滚并finally移除；并发两事件/六线程检查两条Inbox一条通知；真实SQL已提交后注入Error跳过位点确认，关闭reader，再由新reader观察同offset/body，重复处理后通知仍一条并查询Broker位点。该Error不是实际kill JVM。

失败队列测试发错误信封后再发正确消息，观察错误消息被回退重读，后面的通知未执行且Broker位点未越过。Scheduled用例验证真实Spring三profile入口，不把手工调用冒称真实调度。T09仅覆盖提交后位点确认丢失重投，死信重放仍待Day25；没有端到端exactly-once、生产HA/容量、真实外部通知或新浏览器E2E声明。原券EXPIRED、HTTP全程截止、扫描公平性、Day10/20容量失败与审计限制保留。

实际执行结果以docs/progress/day-24.md与docs/reports/day24为准，不能因用例文件存在宣称已通过。
