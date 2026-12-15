# Day26：扫描租约与内部任务审计（工程与必要验收完成）

2026-12-15上海，基线1ed6dcf。已读planning三份计划、Day1约束、Day25实际报告、关闭/退款/Outbox调度和域幂等、真实IT/fixture。远端main实核同1ed6dcf，Docker返回linux。Day25补录Actions49491958768的checks成功，integration152361094498在Maven下载前置失败、集成步骤跳过，base-ci-failure.txt保留；不是业务回归失败，不偷换Day25已验证29026b4的真实两轮结果。无同Day在途工作，选择Day26。

## 当前实现、最小方案与审查分组

关闭/退款已每60秒最多50条，Outbox已有行级token租约，通知due恢复已由Day25实现；不重复构建扫描器。最小三组：①V18操作任务定义、ScanCoordinator/ScanConfiguration的任务级租约及运行审计；②接入ClosureSweep、RefundSweep、OutboxConfiguration既有Scheduled入口；③ScanCoordinatorIT与真实OrderClosureIT增补、报告/运行说明/计划入口。不引入框架、线程池、服务、HTTP运维接口或Day27业务。

涉及上述reconciliation包、V18及三个既有调度文件、两个测试类及本报告。五项验收：两个owner同时领取同任务只一人持有效claim；不同任务独立且网络/域回调不持领取SQL锁；真实过期与新实例恢复，旧token不能完成/覆盖新run；真实provider关闭并释放后旧owner迟到完成不重复释放；内部审计区分RUNNING/COMPLETED/FAILED/EXPIRED和未知计数。最可能失败边界是租约已过期但旧HTTP仍在途，不能把全局任务锁误当业务幂等或远程取消。

## 实现与边界

V18显式迁移创建scan_task_lease和scan_task_run，三条CLOSURE/REFUND/OUTBOX是操作任务定义而非演示业务seed；应用启动不迁移/清库。构造器校验表列和三条定义，缺失明确失败。任务租约5..300秒、默认30，DB UTC时间、RC短事务SKIP LOCKED，UUID token及实例owner；同一任务只覆盖当前有效owner。新claim将旧RUNNING审计置EXPIRED，新run独立token；有效token/未过期CAS释放与审计完成同事务，旧完成被拒。

回调在领取事务之外执行；关闭/退款每项前检查owned，过期停止下一项；在途远程调用不能撤销，资金裁决/库存券幂等仍靠provider和原业务条件写。Outbox保留行级租约/发送确认/至少一次语义，任务租约只是其Scheduled外层，不提供严格顺序或只发送一次。通知due恢复沿Day25原实现，不另包全局锁。

COMPLETED表示本轮扫描回调返回，不表示所有订单关闭/退款成功或消息被业务消费；attempted/errors是调用计数。异常中途没有返回计数时counters_known=false，不能把默认0当作没有业务动作。Error/进程死亡留下RUNNING，下一实例真实租约过期后恢复；无租约续期、生产容量、调度公平性或全程RPC硬截止证明。

## 实际验证过程

已执行 `./mvnw.cmd -B -ntp -Pintegration -Dit.test=ScanCoordinatorIT,OrderClosureIT,RefundFlowIT,OutboxRelayIT -Dfailsafe.failIfNoSpecifiedTests=false verify`，targeted.txt进行中，不预填数量或结果。追加的完整表列/任务定义启动校验在该编译后补入，最终以新完整构建验证为准，不能据旧构建宣称已测新增校验。

真实ScanCoordinatorIT验证两个独立实例并发、实际5秒租约、旧完成拒绝、不同任务/无SQL锁、Error窗口与新实例恢复、异常类名审计和未知计数；真实OrderClosureIT增补在过期旧claim后由新扫描器调用独立provider确认关闭，然后旧本地finish迟到仍只产生两个SKU各一条RELEASE，券/库存不重复释放。该用例不声称真的阻断/取消了网络RPC。未得到实际结果前不标Day26完成。

历史限制继续保留：原扫描每批50、无公平游标/统一退避，通知每origin有限预算不等于eventId全局限流、原Outbox无限退避、券EXPIRED状态、读超时/池超时与释放失败、4项中危审计。v0.2/v0.3与个人学习v0.1/亲自复现独立；手册/PDF、.gitignore和其他项目不归入业务修改。

targeted.txt于16:04:31上海BUILD SUCCESS，3分34秒，实际OrderClosure8+OutboxRelay4+RefundFlow5+ScanCoordinator5共22项IT，0失败/错误/跳过，普通Trade5/provider2项也通过。真实BUSINESS、CLAIM、RESTART、CRASH、BOUNDARY、AUDIT六组标记均出现，包含新旧两个coordinator、实际5秒租约、provider关闭/两SKU只释放一次、旧audit拒绝、无SQL锁回调及未知计数。

在该构建后补充启动完整列/三任务定义校验，并将仅检查并发互斥的测试租约放宽到30秒（不等待过期，避免把短租约期间的调度延迟误作并发失败）；真实过期用例仍5秒，未放松断言。最终完整 `-Pintegration verify` 已启动full-integration.txt，结果尚待，不拿旧定向冒称新校验已测，也不提前完成Day26。

完整构建期间复查发现审计TIMESTAMP字段应按会话当前时间写入，不能直接使用UTC表达式，否则非UTC会话可能二次转换；已把审计finished_at改CURRENT_TIMESTAMP，DATETIME租约及所有有效性判断仍保持UTC_TIMESTAMP。补充隔离的+08:00真实会话用例，复现旧SQL表达式偏移后校验新完成/过期时间顺序和UTC租约。运行中的完整构建已复制旧class资源，因此它属于此项修正前快照；之后相关定向与最终新SHA远程全量会核验新实现，不混用结果。

时区修正前full-integration.txt于16:21:45上海BUILD SUCCESS，13分34秒，Trade127（原121+Scan5+Closure新1）/provider8项IT，0失败/错误/跳过，普通7项亦通过。包含最终启动完整性校验与受限迁移账号V18升级，但不含之后的时区修正及新增第6项Scan测试；不能冒称已验证非UTC场景。已顺序启动timezone-final.txt，最终相关定向应为23项，以实际输出为准，不与旧完整快照拼接新全量。

timezone-final.txt于16:25:51上海BUILD SUCCESS，3分35秒，OrderClosure8+OutboxRelay4+RefundFlow5+ScanCoordinator6共23项IT，均0失败/错误/跳过，普通7项亦通过。实际+08:00会话复现旧UTC表达式写入TIMESTAMP的差值-28799秒，新完成/过期审计顺序正确，UTC租约仍实际过期并恢复。该时区仅限隔离测试连接，未改服务器全局时区。CLAIM/RESTART/CRASH/BOUNDARY/AUDIT/BUSINESS及TIMEZONE七组事实均有真实日志。

最终源码相关必要检查通过，三组已正常提交并推送：2a99ffc（V18/协调器）、1683121（既有调度接入）、3046c2a5cb6b28cc21c2a8a12a13f004fb415ec1（测试/报告）。Actions49497531831 attempt1的raw API head_sha实核为3046c2a；checks152379279129成功，普通7项、前端9文件27项、构建及high审计门槛通过，仍有4项中危。integration152379850918正在执行真实全量两轮，不预填通过。本机未重复运行时区修正后的完整全量，保留前完整快照与新23项定向，不填未执行结果；工程此刻尚未结项，不推进Day27。

## 最终远程验收与交付

[Actions49497531831 attempt1](https://github.com/JoeyXXia/trade-java/actions/runs/49497531831)最终completed/success，raw API head_sha为3046c2a5cb6b28cc21c2a8a12a13f004fb415ec1，2026-12-15 16:44:58上海更新。checks152379279129与integration152379850918均成功；后者真实执行`bash ./mvnw -B -ntp -Pintegration verify`两次，实际每轮Trade128/provider8项IT，0失败/错误/跳过，耗时7:44与7:27；每轮普通Trade5/provider2也通过。Trade128是原121加Scan6和Closure新1共7项新增，不是两轮256项新增测试。

每轮ScanCoordinator6、OrderClosure8均通过，BUSINESS/CLAIM/RESTART/CRASH/BOUNDARY/AUDIT/TIMEZONE七组标记各出现两次。两次非UTC会话的旧SQL表达式差值均-28799秒，修正后完成/过期审计顺序正确，UTC租约实际过期恢复。Day25既有真实Broker移交重读`retainedRedeliveryCannotBypassDead=true`也出现两次，未绕过原恢复审计。完整回归同时覆盖真实Redis、RocketMQ、受限账号MySQL迁移及独立provider；没有以mock、H2或跳过替代。

证据索引：[本地快照](../reports/day26/local-verification.json)、[远程事实](../reports/day26/github-actions.json)、[checks原日志](../reports/day26/github-job-152379279129.txt)、[integration原日志](../reports/day26/github-job-152379850918.txt)。前述“进行中/尚待”为当时过程记录，最终源码的完整验收来自本节远程两轮；本机完整127项仍只代表时区修正前快照，最终源码本机仅声明真实相关23项。

Day26工程与必要验收完成，代码三组正常提交已推送main；本节、入口及证据以另一个文档结项提交归档，该后续提交不冒称被3046c2a的CI验证。无本轮必要验收阻碍。任务租约不能取消在途HTTP、两个逻辑coordinator不等于两台已部署JVM、Error注入不是真kill进程、审计不等于业务必然完成等限制继续成立；个人学习复现独立保留。只完成Day26，Day27未开始。
