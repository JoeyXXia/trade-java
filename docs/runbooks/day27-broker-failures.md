# Day27：如何解释真实消息故障窗口

本日延用锁定MySQL/RocketMQ与Outbox/Inbox，生产源码、数据模型和服务拓扑不变。新增测试专用回环TCP代理；它按RocketMQ帧解析UPDATE_CONSUMER_OFFSET的group/offset，仅丢弃被选中的真实帧，不替代Broker或伪造响应。代理不打包进应用。最终实际数量、源码SHA及原始日志见[进度](../progress/day-27.md)和reports/day27。

## 故障矩阵

|窗口|注入位置与持久事实|恢复及后置断言|
|---|---|---|
|T08发送前|已提交订单/Outbox，claim已提交SENDING，Sender在调用真实transport前抛Error|真实5秒行租约过期，新relay领取，实际一次wire发送；SENT、attempts2，Inbox/通知各1|
|T08发送后|真实Broker SEND_OK后、Outbox标记前抛Error|旧SENDING过期，重发同id/body，Broker不同offset两份；逐份消费后Inbox/通知仍各1|
|T09请求丢失|Inbox/通知SQL已提交，生产commit(Map,true)的单向位点请求帧在TCP代理被丢弃|旧消费者关闭期间仍过滤补交，独立查询Broker仍旧位点；新实例无seek自然重读同offset/body，重复消费无额外效果，最终位点推进|
|T09响应丢失对照|明确调用同步OffsetStore API；真实Broker成功响应帧被丢弃|客户端真实超时，在旧客户端shutdown前独立查询Broker位点已推进；重启不会因客户端超时自动退回旧位点，Inbox/通知各1|
|既有DEAD重放|沿用NotificationRecoveryIT的真实Broker、失败持久移交与审计重放|仍需回归原hash/身份、预算和一次业务效果，不把显式seek误称真实网络ACK丢失|

测试订单/付款通知事件是隔离SQL夹具，用来核对消息事务与通知幂等，不冒充一次完整支付HTTP业务流程。Error明确模拟崩溃点，不是真kill JVM。300/500ms空poll仅为观察窗口，送达/重读事实还依赖捕获的消息、offset及数据库断言；不将短期空poll解读为永久没有消息。

T08的wireCalls计真实transport.send调用次数，不是TCP包数；T09的tcpDroppedFrames计代理实际解析并拦截的完整RocketMQ帧数。构建耗时是这次验收时长，不是吞吐/延迟基准。

## 为什么要区分请求和响应

锁定[DefaultLitePullConsumerImpl](https://github.com/apache/rocketmq/blob/rocketmq-all-5.3.1/client/src/main/java/org/apache/rocketmq/client/impl/consumer/DefaultLitePullConsumerImpl.java)的commit(Map,persist)先更新内存，persist=true再调用persistAll；[RemoteBrokerOffsetStore](https://github.com/apache/rocketmq/blob/rocketmq-all-5.3.1/client/src/main/java/org/apache/rocketmq/client/consumer/store/RemoteBrokerOffsetStore.java)默认使用oneway位点更新。true表示尝试持久化，并不等于同步等待Broker确认。生产路径继续用既有提交方法，本日未把它换成同步调用。

因此不能给生产单向提交编造一个“成功响应丢失”。实际丢失提交请求，Broker可能保持旧位点，重复消费靠Inbox及业务唯一键；同步对照丢失响应时，Broker可能早已更新，超时表示调用方未知。测试解析并断言请求oneway标记，响应对照还断言被截获的是SUCCESS，不用本地抛异常假装网络已丢包。

旧Day24的LostAck是SQL提交后、位点提交回调执行前的Error注入；旧Day25显式seek模拟原投递返回。它们保留原故障边界与历史结果，本日新增网络帧实验补充证据，不把旧记录改写成网络响应丢失。

两类位点查询使用独立客户端READ_FROM_STORE，探针不assign/poll；请求窗口先建立并实测旧基线，再注入新提交丢失。新消费者仅正常assign，不手工seek旧offset。关闭旧消费者时保持过滤器，避免周期/退出flush意外修复故障后还声称发生了重投。仅此隔离单队列实验，不证明多owner自动rebalance、Broker崩溃磁盘恢复、网络分区所有组合或exactly-once传输。

请求丢失用例等待旧故障连接关闭，过滤期间先再次查到旧Broker位点，再撤销过滤。测试订单创建与事件追加同一本地事务提交；付款通知事件仍为合成夹具，不声称真实支付提供方完成了扣款。

## 运行

```powershell
. ./scripts/env.ps1
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=BrokerFailureWindowsIT,OutboxRelayIT,NotificationInboxIT,NotificationRecoveryIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
./mvnw.cmd -B -ntp -Pintegration verify
```

前一命令包含新增四窗口及既有Outbox/Inbox/有限恢复。代理监听127.0.0.1，Broker容器端口经专用映射接入代理，未改宿主机网络配置；原OutboxRelayIT和其他fixture默认不启用代理。测试退出关闭socket与虚拟线程，不引入常驻代理服务或新框架。

本日远程验收遇到Central下载Maven安装包的HTTP429，已将同一3.9.11 zip地址改为Apache官方archive，原SHA256校验保留，两个Bootstrap步骤保留详细日志及有限重试；没有升级Maven或改依赖仓库。本机原下载未完成，复用已测得匹配原SHA256的项目内zip缓存，见reports/day27对应记录；新URL下载以远程实测为证。不能因某一下载源恢复而宣称所有依赖网络均可用。

## 方案取舍

Outbox与本地业务同事务解决本地提交后发送意图丢失；发送确认到本地标记之间仍会重复。Inbox/通知同事务和唯一键保证本地业务效果，不能消除网络重复。若本地SQL失败，不能把未完成业务当作成功消费；Day25可先持久移交SQL恢复账本再确认原MQ位点，后续由原身份恢复/审计重放负责。

[RocketMQ事务消息官方说明](https://rocketmq.apache.org/docs/featureBehavior/04transactionmessage/)可作为学习对照：它协调本地事务与消息可见性的最终一致性，不提供跨服务数据库ACID。本日未实施可选事务消息实验，不能把资料中的半消息/回查机制写成项目已测功能。Day28对账、版本发布与后续拆分未在本日实施。

历史限制继续保留：原Outbox无限退避、恢复预算按原投递而非eventId全局限流、单group/队列owner需运维保证、扫描公平性和HTTP全程截止未证明、券EXPIRED缺口、Day10/20池超时与释放失败、4项中危审计及V15/V17历史基线限制。CI通过不消除这些边界。
