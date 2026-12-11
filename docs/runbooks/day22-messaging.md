# Day22 RocketMQ 普通传输

复用 Day1 锁定的 Broker/原生 Java client **5.3.1**，镜像摘要见 deploy/versions.env。不是 gRPC SDK，没有 Proxy、Spring MQ starter 或新的服务拆分。默认 profile 不创建 MQ 客户端；显式 messaging profile 才创建生产者。没有 HTTP 发消息接口、后台业务消费、Outbox relay 或 Inbox。

## 本地独立环境

在仓库根目录执行；需 Docker Linux 引擎。端口 19876、10911 必须空闲。这个单 Broker 环境仅用于本机学习，无鉴权、无 HA，不对外开放；不复用 Day1 原生进程的数据目录。

```powershell
docker compose --env-file deploy/versions.env -f deploy/mq/compose.yml config --quiet
docker compose --env-file deploy/versions.env -f deploy/mq/compose.yml up -d
docker compose --env-file deploy/versions.env -f deploy/mq/compose.yml logs --tail 50
docker compose --env-file deploy/versions.env -f deploy/mq/compose.yml exec broker sh mqadmin updateTopic -n namesrv:9876 -b 127.0.0.1:10911 -t CommerceFlowEvents -r 1 -w 1
docker compose --env-file deploy/versions.env -f deploy/mq/compose.yml exec broker sh mqadmin updateSubGroup -n namesrv:9876 -b 127.0.0.1:10911 -g CommerceFlowReaders
docker compose --env-file deploy/versions.env -f deploy/mq/compose.yml exec broker sh mqadmin topicRoute -n namesrv:9876 -t CommerceFlowEvents
```

等待日志出现 boot success 后再执行管理命令；命令失败就停止排查，不把容器 Running 当作消息可用。自动建 topic/group 已关闭，管理命令是显式操作。NameServer 容器内9876映射宿主19876；Broker 通告127.0.0.1:10911，内外端口相同。适配器关闭 VIP channel，无需暴露10909。容器内其他应用不能使用这个仅面向宿主的通告地址；不能只换端口映射而不改通告地址。

broker-init是同一锁定镜像的一次性卷初始化，不是业务服务：无网络、只读根文件系统，仅将本项目broker-data卷顶层目录属主设为3000:3000、权限0750，不递归改写或删除消息。Broker等待其成功后启动，仍使用镜像普通用户rocketmq。首次真实CI已证实Docker创建的空卷为root:root/0755，原配置因此无法创建store/lock；不要改成777、root运行Broker或清卷规避。

```powershell
. ./scripts/env.ps1
$env:MQ_NAMESRV_ADDR='127.0.0.1:19876'
$env:MQ_TOPIC='CommerceFlowEvents'
$env:MQ_PRODUCER_GROUP='CommerceFlowWriters'
java -jar backend/trade-service/target/trade-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=messaging
```

客户端 start 成功不代表连接就绪；health 的 mqRoute 项只检查路由元数据可见性，可能受 SDK 缓存影响，不能证明 Broker 当前存活、落盘或消费完成。health 仍隐藏详情。真实连通性以本日隔离测试的 send+poll 字节断言为准。启动应用不发探测消息，不改业务数据库。

停止应用后执行 `docker compose --env-file deploy/versions.env -f deploy/mq/compose.yml down`；不加 `-v`，保留持久消息卷，不自动清库。

## 生产与消费边界

RocketMqTransport.send(eventId, bytes) 使用固定 topic 和调用方提供的稳定 key，最多60KiB正文，3秒 SDK send timeout，关闭 SDK 自动发送重试。SEND_OK 仅表示 Broker 确认，不是消费者业务成功。单机 ASYNC_FLUSH 不等于磁盘同步持久化或副本仲裁。异常/超时可能已经发送，不能解释成“一定没发送”，未来 relay 应用原事件ID重试；RocketMQ key 不是唯一约束，不自动去重。

consumer(group) 返回 **DefaultLitePullConsumer**，autoCommit=false，初始无已存位点时从最早开始。调用方负责 start、fetchMessageQueues、assign、poll 与 finally shutdown。Assign 模式由调用方独占分配队列，不自动 rebalance；多个实例分配重叠队列会重复处理，本日未提供生产调度器。队列内有序不代表 topic 跨队列全局有序。

poll 只是收到内存消息。成功处理后用 `commit(Map.of(queue, lastSuccessfullyHandledOffset + 1), true)` 持久化该队列的下一位点。不能越过失败消息提交更大的位点。5.3.1 的旧 commitSync 方法已弃用，使用 commit；persist RPC 不提供业务事务原子性，须独立查询确认，不因方法返回就承诺 exactly-once。测试用新的消费者读取 Broker 位点，并验证无重复读；未提交则 seek 重读。业务事务提交后、位点提交前崩溃会重投，未来 Inbox 必须抵御重复。本日没有失败重试队列、DLQ、业务 ACK 自动化或 Inbox 声明。

## 真实验证

```powershell
. ./scripts/env.ps1
$env:MAVEN_USER_HOME=Join-Path (Get-Location) '.tools/maven-user'
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=RocketMqTransportIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
./mvnw.cmd -B -ntp -Pintegration verify
```

定向测试是隔离的真实 NameServer/Broker 容器，读取同一锁定摘要；每次显式创建1队列 topic/group，不依赖 Compose 数据。测试 Broker 内外使用相同随机端口，以满足通告地址可达性；本机/CI均要求测试运行在 Docker 宿主。没有 Docker 则失败，不静默 skip。普通 verify 不执行 IT；CI integration 原有两轮全量 verify 会自动包含此 IT。日志和失败修正见当日报告；不会把定向2项IT称为全量。

fixture的管理命令返回成功后，还须等NameServer公布路由；RocketMqTransportIT使用独立元数据探针以45秒轮询预算检查1队列路由，超预算明确失败并保留异常。探针不发消息，关闭后用例重新创建客户端。此检查是基础设施就绪，不重试用例、发送或业务提交。原两次CI均因建topic后即时查路由返回CODE17失败，真实失败事实保留在报告中。

源码学习：[5.3.1 LitePull API](https://github.com/apache/rocketmq/blob/rocketmq-all-5.3.1/client/src/main/java/org/apache/rocketmq/client/consumer/DefaultLitePullConsumer.java)、[实现及位点处理](https://github.com/apache/rocketmq/blob/rocketmq-all-5.3.1/client/src/main/java/org/apache/rocketmq/client/impl/consumer/DefaultLitePullConsumerImpl.java)、[官方 Pull/LitePull 消费模型](https://rocketmq.apache.org/docs/4.x/consumer/03pull/)。先解释队列分配、位点与业务提交的差异，再亲自断网/不提交复现；AI测试不替代个人学习。
