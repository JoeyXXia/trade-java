# Day25：通知版本与SQL死信恢复

仅作用于Day24的本地站内通知消费者，不增加服务/框架、不更改资金和库存事实。Outbox发布仍沿用Day23无限持久退避；本日的有限重试与死信指消费侧SQL恢复账本，不是RocketMQ原生DLQ，也不代表全项目所有扫描均有有限重试。

## 版本和升级

停止旧Trade写入，备份，按既有数据库手册显式执行scripts/migrate-day2.ps1到V17；应用不自动迁移/seed/clean，未升级则查询列失败。V17只有本服务表，不扩账号权限。

notification_progress按逻辑consumer/order维护last_version，同Inbox和通知事务更新。新v2先到而水位0时抛VersionGap，整笔回滚后交恢复账本；v1到达推进1，下次恢复v2推进2。旧版本不降低水位，但合法旧付款事实仍走通知唯一键，避免升级前缺失通知永久丢失。该消费者从不修改订单PAID/CLOSED、收款、库存或券；不是通用订单状态投影，也没有新增ORDER_CLOSED发布契约。真实支付/关闭竞争以既有OrderClosureIT为准。

若前序版本晚于自动预算，后续事件会停在DEAD，需补齐前序后人工受控重放；有限预算不保证任意迟到最终自动成功。

升级水位仅从notification_inbox与仍保存的trade_outbox映射取MAX，保留旧Inbox，不假设历史连续消费或能重建提交顺序。无法映射Outbox的历史Inbox不得擅自补号，先核对数据；旧水位之下的付款仍用业务唯一键处理。不依赖跨队列全局顺序。

## 持久移交与有限重试

NotificationConsumer开启恢复后，业务成功或失败记录成功提交，才允许提交原MQ下一offset。这个“移交成功”不表示业务已经成功：记录若失败，仍回退原offset停本批；回退本身失败则停止owner后续poll。持久账本采用topic/broker/queue/offset唯一身份，不使用MQ msgId替代eventId。原message key/body不变，注册重复原始投递不增加记录或预算。

同一原投递已有恢复记录时，Broker重读只核对原正文hash并确认，不能再次直接执行Inbox；无论记录正在RETRY/PROCESSING、已DEAD或DONE，都由持久恢复流程拥有执行权。否则原位点确认丢失可能绕过DEAD的人工审计。发生原位置正文冲突时拒绝确认，须人工核对Broker/数据库历史；不能删Broker卷或手工推进位点绕过。

初始失败计attempts=1、2秒后可领取；第二次失败后4秒到第三次，最多3次（包含初始），失败终结DEAD不再自动领取。每轮最多10条；DB UTC时间、RC短事务SKIP LOCKED领取、UUID token和30秒租约；Inbox在领取事务之外提交，再用有效token确认DONE/RETRY/DEAD。旧owner不能覆盖新租约。进程在Inbox成功后、账本确认前死亡，过期后可重做，同Inbox/通知唯一键保护；若已耗尽预算则进入DEAD供人工核对，不据此推断业务必然失败。

预算按恢复记录计；相同eventId发布到不同offset会有不同恢复记录，业务仍共用Inbox去重。这不是按eventId的全局重试限流或容量保证。

空正文或超过60KiB不保存原正文，只留hash/元信息并直接DEAD，不可重放。正常正文原样存BLOB，无编辑接口，重新执行前核对存储hash。last_error仅异常类名，不保存异常消息/口令。预算统计初始失败与领取尝试，不证明每次领取都实际执行了业务；批次中途失败或进程死亡可能消耗未知结果预算，进入DEAD后需先核对Inbox和通知事实。毒消息不会在同一次调用无限循环；DB/网络严格全程时限、容量、重试公平性、积压运维与数据清理没有性能实测保证。租约无续期，处理过慢可能重复。

## 管理员查看和受控重放

显式database+messaging+inbox仍沿Day24接线；同一group/队列必须运维保证单owner，没有自动rebalance/分布式owner锁。原Scheduled入口在poll后处理due恢复记录，无新增自动服务。

GET /api/operations/notification-failures 只允许ADMIN，最多返回前50条DEAD元信息，不返回body。POST /api/operations/notification-failures/{id}/replay 同样仅ADMIN，body：

```json
{"requestId":"4d18ebc1-54ed-467e-822f-c22a26cb386e","reason":"故障原因已排除，按原身份复验"}
```

requestId需新UUID，reason非空且最长200字符。只允许有原正文的DEAD，每条最多3轮人工重放；每轮最多3次自动尝试。actor取已验证JWT subject，不接受客户端传actor。审计(requestId/failureId/actor/reason)与重置RETRY预算同事务，审计失败不重置；同requestId同参数重复返回当前状态，不增加审计和预算，不同参数冲突。仍使用原key/body和Inbox/通知唯一键，不能通过换eventId或改正文“修好”毒消息；无强制标DONE接口。

输入错误400、当前状态/预算/请求身份冲突409、记录不存在404；权限校验继续由真实JWT/方法授权负责。管理员接口无新前端页面。无分页扫描公平性承诺；超过50条时需按只读SQL定位后谨慎按ID操作，禁止直接改账本状态绕过审计。

只读定位：

```sql
SELECT id,state,attempts,replay_count,last_error,next_attempt_at,lease_until
FROM notification_failure ORDER BY id LIMIT 50;
SELECT request_id,failure_id,actor_id,reason,created_at FROM notification_replay_audit ORDER BY created_at DESC LIMIT 50;
```

## 验收与限制

```powershell
. ./scripts/env.ps1
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=NotificationInboxIT,NotificationRecoveryIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
./mvnw.cmd -B -ntp -Pintegration verify
```

真实MySQL、RocketMQ NameServer/Broker、独立reader位点查询；SQL CHECK注入令通知失败，记录成功后才确认MQ；三次DEAD后移除故障，再受控原样重放，通知仍一条。另有真实Spring方法授权的买家拒绝/ADMIN元信息查看、审计FK失败回滚、预算上限、V16历史升级、水位缺口及租约恢复。Error故障注入不是实际kill JVM；尚无管理员HTTP全链路浏览器E2E、生产HA或容量结论。

本日不创建新资金状态迁移、不实现Day26通用扫描整合；历史券EXPIRED、HTTP全程截止、池超时/释放失败与中危审计限制保留。实际命令、失败修正和最终结果以docs/progress/day-25.md与docs/reports/day25为准。
