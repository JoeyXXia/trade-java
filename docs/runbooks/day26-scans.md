# Day26：任务级扫描租约与审计

现有关闭/退款/outbox已有Scheduled入口。本日增加三类任务级协调，不重写各业务状态机或引入调度服务/线程池；通知due恢复继续沿Day25，不再套全局任务锁。

## 启用和迁移

先停止旧Trade写入并备份，通过既有scripts/migrate-day2.ps1显式升级到V18。三条任务定义是操作元数据，非演示业务seed；应用不自动创建定义、迁移或clean。ScanCoordinator启动检查租约/审计列和三个任务定义，缺失失败，不能用空表假装正常运行。

仅database profile装配ScanConfiguration。关闭/退款仍由database+payments启用，原每60秒、每批50；Outbox仍database+messaging+relay启用，原间隔/批量保持。commerceflow.scans.lease-seconds默认30，可5..300；无租约续期。没有新增HTTP操作或管理前端。

## 领取与旧owner边界

RC短事务按CLOSURE/REFUND/OUTBOX分别领取，FOR UPDATE SKIP LOCKED与数据库UTC时钟决定是否可领取；UUID token标识本次run，owner_id标识该ScanCoordinator实例。不同任务不共用一把全局锁，同任务租约有效期间只一持有者。SQL锁在回调前释放，网络调用不包在领取事务里，入口拒绝外层业务事务。

租约是DATETIME且统一UTC表达式；审计起止是TIMESTAMP，使用CURRENT_TIMESTAMP，由MySQL按会话时区转换存储。不要将UTC表达式直接当本地TIMESTAMP写入造成二次转换，参见[MySQL8.4时间类型官方说明](https://dev.mysql.com/doc/refman/8.4/en/datetime.html)。+08:00真实会话用例单独核对完成/过期审计顺序与UTC租约，不改服务器全局时区。

关闭/退款在每项前检查有效token，过期不再开始下一项；已经进入的HTTP不能撤销。提供方原子仲裁、固定意图/退款号、本地条件更新及库存/券幂等继续负责业务正确性，任务锁不取代它们。Outbox还保留原行级租约/确认，任务锁不保证只发送一次或消费一次。

完成时有效token和截止时间CAS释放租约，并在同事务完成对应审计；旧owner不能更新新run或把旧EXPIRED改成COMPLETED。新owner领取过期任务时将旧RUNNING审计改EXPIRED，再建立新run。Error/进程死亡留下RUNNING，下一实例在过期后恢复；EXPIRED不表示业务一定失败，也不证明旧网络请求已经停止。

COMPLETED仅指扫描回调返回，可能存在逐项errors或仍CLOSING/REQUESTED的未知业务；attempted/errors为调用计数。FAILED表示异常退出，只存异常类名；没有完整返回计数时counters_known=false，不能把默认0当成没有执行任何业务。数据库/网络全程截止和扫描公平性仍未证明；同JVM原Scheduler可能串行调度，没有新增并行吞吐承诺。

关闭/退款attempted为逐项业务入口调用数，不是HTTP请求数；Outbox为行领取数，errors为退避/租约丢失合计，不是消费者失败数。只有取得claim才建立run，未领取的触发不新增审计。原间隔是每实例触发周期，不是跨实例全局限频；完成释放后另一实例仍可再次扫描。

## 只读审计

```sql
SELECT task,token,lease_until FROM scan_task_lease ORDER BY task;
SELECT task,owner_id,outcome,started_at,finished_at,counters_known,attempted,errors,failure_class
FROM scan_task_run ORDER BY started_at DESC LIMIT 50;
```

不要手工改token/结果“修好”任务，也不要删运行中的审计。审计暂不自动清理，无告警/分页UI和保留容量实测；暂停进程不会撤销已在途远程动作，恢复前按真实订单、提供方、退款/Outbox账本对账。

## 验证

```powershell
. ./scripts/env.ps1
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=ScanCoordinatorIT,OrderClosureIT,RefundFlowIT,OutboxRelayIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
./mvnw.cmd -B -ntp -Pintegration verify
```

真实MySQL两个独立coordinator并发领取、实际5秒过期、旧finish拒绝且新run计数不被覆盖、回调内NOWAIT能锁租约行、Error后新实例恢复；没有用Redis或mock假装分布式锁。OrderClosureIT真实独立provider关闭后，新扫描器释放，旧本地finish迟到仍只两个SKU各一条RELEASE，physical不变、reserved归零、券仅释放一次；这是本地迟到完成注入，不声称真的挂起并取消了TCP请求。

退款与Outbox现有真实集成同时回归，Outbox真实Scheduled入口也会通过任务协调器。完整结果以docs/progress/day-26.md和reports/day26为准。历史券EXPIRED、扫描50条无公平游标、HTTP全程读取截止、Day10/20池超时/释放失败、中危审计、消息重复与单消费者owner限制保留，不因CI成功而抹掉。不推进Day27新消息故障实验或发布新工程标签。
