# Day23 Outbox 发布

范围：Trade 本地业务事务+Outbox、租约领取、RocketMQ 普通消息发送及未知结果重投。没有 Inbox、业务消费副作用、全局顺序、DLQ 或 exactly-once。继续使用锁定 MySQL8.4.13/RocketMQ5.3.1；Day22 的普通传输和独立 Compose 保留。

## 事件与数据库契约

所有现有六种事件通过 OutboxEvents.append 写入：ORDER_CREATED、ORDER_PAID、ORDER_SHIPPED、ORDER_DELIVERED、REFUND_SUCCEEDED、ORDER_RETURNED。调用方必须已有业务事务；同一事务更新 trade_order.event_version 并插入 trade_outbox，失败整体回滚。该序号是同订单已发出事件的序号，不是库存版本、订单状态版本或 schemaVersion。

统一信封：eventId（稳定UUID及MQ key）、schemaVersion=1、eventType、aggregateType=ORDER、aggregateId/orderId（相同订单ID字符串）、version（正整数、匹配aggregate_version）、occurredAt（Instant）、traceId。原 payment/refund/shipping 金额、币种、流水/运单细节继续由原业务保存；relay校验共同信封与账本一致性，不代替未来消费者的业务校验。

V15 是显式迁移，应用启动不跑 Flyway、seed 或清库。首次启用 relay 前先停止写入该库的 Trade 进程，备份数据并运行既有迁移脚本；新版本启动查询 event_version，未迁移则失败。迁移仅为历史未发送数据补齐版本及统一 aggregateId/type，不改变eventId、业务详情或已发生的资金/库存事实。历史序号按(created_at,event_id)确定，不能声称重建了历史真实提交顺序；启用前尚未发布这些Outbox行。

迁移使用窗口派生表及 NO_MERGE，不扩大既有迁移账号权限，不创建需要额外授权的显式临时表。MySQL 的物化规则见[派生表优化](https://dev.mysql.com/doc/refman/8.4/en/derived-table-optimization.html)与[UPDATE](https://dev.mysql.com/doc/refman/8.4/en/update.html)。MySQL DDL 非整套事务；失败后按实际Flyway状态排查和修复，禁止clean或自动清库重来。

## 领取、发送与恢复

```mermaid
sequenceDiagram
  participant B as 业务事务
  participant DB as Trade MySQL
  participant R as Relay
  participant MQ as RocketMQ
  B->>DB: 业务+事件序号+Outbox 同事务提交
  R->>DB: 短事务 SKIP LOCKED 领取 PENDING/过期SENDING
  DB-->>R: 提交租约token、截止时间及attempts
  R->>MQ: 事务外发送，使用原eventId/body
  MQ-->>R: SEND_OK（仅Broker接受）
  Note over R,DB: 此处崩溃：仍SENDING，租约过期后同ID重发
  R->>DB: 有效token/租约 CAS 标记 SENT
```

claim 每批1..20条（默认10），使用 READ_COMMITTED/REQUIRES_NEW 短事务；数据库UTC时钟裁决 due/lease。未到重试时间不领取，未过期SENDING不领取，过期可由其他实例重新领取并换UUID token。网络发送前检查持有权，确认/失败更新也检查 token 和未过期截止时间；旧持有者不能覆盖新持有者。runBatch拒绝在业务事务内调用，发送期间不持有领取事务的行锁。

发送失败/超时或不合法信封保留PENDING，以原eventId/body退避重试；首次2秒，逐次翻倍，上限300秒。只保存异常类名，不保存载荷、口令或异常消息。生产默认租约30秒，可配置5..300秒；批量过大或RPC慢时部分租约可能到期，发送中到期仍可能产生重复。没有租约续期或容量保证，fencing防止的是错误标记，不能撤销已发消息。

SENT仅说明Broker确认后有效持有者完成本地标记，不表示业务消费者完成，也不是单机ASYNC_FLUSH同步落盘/HA证明。Broker接受后本地标记前崩溃、响应丢失和租约竞争均可能重复；必须保留事件身份，不能用新UUID“重试”。不按跨队列或跨实例到达顺序处理业务，后续Inbox/版本处理仍待Day24/25。非法信封当前退避保留，没有有限重试上限/DLQ或管理重放接口。

## 显式启用

沿用[身份与数据库手册](identity.md)与[Day22 MQ运行手册](day22-messaging.md)完成本机 Compose、显式topic/group、数据源及JWT环境配置。停止 Trade 写入后先执行根目录的既有 `./scripts/migrate-day2.ps1`；不要在使用该库的旧进程运行时混合升级。没有自动迁移或演示数据。

```powershell
. ./scripts/env.ps1
./mvnw.cmd -B -ntp verify
# 原数据库/JWT环境按既有database手册设置，MQ变量按Day22手册设置。
java -jar backend/trade-service/target/trade-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=database,messaging,relay
```

仅 messaging 不发布账本；必须 database+messaging+relay 三profile同时启用。调度默认间隔/初始延迟1000ms，可用commerceflow.outbox.delay-ms；batch-size默认10、lease-seconds默认30，非法batch/lease配置启动失败。没有新增HTTP操作入口。停止进程可停relay，已有SENDING等待租约过期恢复；停止Compose不加-v，保留卷。

观察可用只读SQL：

```sql
SELECT state,COUNT(*) FROM trade_outbox GROUP BY state;
SELECT event_id,event_type,aggregate_version,state,attempts,next_attempt_at,
       lease_until,sent_at,last_error FROM trade_outbox ORDER BY created_at,event_id LIMIT 20;
```

不通过手工改SENT掩盖失败。不建议直接改payload或跳过租约重放；损坏数据应先查原始业务事实与迁移证据。记录attempts不代表有同样多条MQ消息（失败可能未到Broker，也可能已接受）。扫描索引不等于扫描公平性/吞吐承诺；网络全程截止、旧券EXPIRED状态等限制仍见历史报告。

## 验证与学习

```powershell
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=OutboxStoreIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=OutboxRelayIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
./mvnw.cmd -B -ntp -Pintegration verify
```

Store测试为真实MySQL：V14历史六事件升级、回滚、并发序号、领取/租约、未提交不可见。Relay测试为真实MySQL+NameServer/Broker：断连退避、非法信封拦截，以及真实send成功后、标记前注入Error，保留SENDING；实际租约过期后重投，消费观察两条同key/同body、不同queue offset，最终SENT。Error是进程崩溃窗口注入，不是声称真的杀了JVM/机器；这不是Inbox去重或业务副作用只执行一次的证据。

另用实际Spring配置验证三profile守卫及Scheduled入口会发送到真实Broker。Day23只覆盖T08的发布/重投部分；总计划矩阵中的“重复消费无额外影响”必须等Day24的Inbox与业务事务验收后再声明。

原始命令/失败与实际结果见[Day23进度](../progress/day-23.md)及reports/day23。先亲自解释双写失败窗口、租约与fencing的区别，再运行崩溃负例；工程测试不替代本人学习复现。
