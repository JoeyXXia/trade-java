# Day25：版本、有限重试与受控重放

最新状态（2026-12-15）：Day25工程与必要验收完成。最终源码29026b4的本机相关15项及远程完整两轮Trade121/provider8项IT均通过；早先本机完整121项是移交边界修正前快照，明确分开记录，不冒称修正后本机全量。Day26未开始，个人学习复现仍独立待完成。

2026-12-15上海，基线a8d92ad。远端main实际一致，Docker返回linux；Day24结项Actions49289149996 completed/success，没有同Day在途业务改动。已读planning三份计划、Day1约束、Day24代码/报告、Inbox/消费者/显式调度及真实fixture。原.gitignore、手册、PDF和其他项目保持独立，不做Day26。

## 最小方案与审查分组

现有Inbox/通知同事务且SQL成功后才提交位点，但无版本进度、有限重试或死信，坏消息会阻塞队列。本日三组：①V17与NotificationInbox版本水位；②NotificationRecovery持久重试/SQL死信、消费者及Scheduled接线、ADMIN查看/重放接口；③真实MySQL/Broker/方法鉴权验收和本报告/运行说明。

五项可观察验收：v2先到留下可恢复记录，v1后到再恢复v2；旧版本不降低水位且不改CLOSED/PAID订单；毒消息最多3次自动尝试后DEAD不再自动领取；失败账本提交后才推进MQ位点；ADMIN受控重放保留原身份/正文、审计与通知唯一键，普通买家拒绝。最易失败边界是业务SQL成功而重试账本标记前崩溃、旧租约覆盖新owner，以及重放换号/改正文绕过去重。

## 实现边界

仅维护通知消费水位，不由MQ改写订单、支付、关闭资金状态。当前发布契约只有六种ORDER事件，没有ORDER_CLOSED，不能伪造新增关闭事件验收；关闭竞争仍由既有真实OrderClosureIT回归。本日另用CLOSED订单的延迟ORDER_PAID消费检查订单状态不倒退。旧付款事实仍可生成幂等站内通知，不等于重新付款或把关闭订单改为PAID。

V17显式建版本进度、SQL恢复账本与重放审计；历史水位仅从仍有本地Outbox可映射的成功Inbox取MAX，作为升级前已消费基线，不能证明历史连续消费或重建真实提交顺序。找不到原Outbox的历史行不伪造版本，需运维核对。新版本缺口回滚Inbox/通知/水位，进入持久恢复；旧版本只允许幂等通知，水位GREATEST不倒退。

原队列唯一topic/broker/queue/offset定位恢复记录，eventId仍来自原key/body，不用MQ msgId。首次失败计1，2秒后第二次、再4秒第三次，最多3次，之后SQL DEAD；DB时间/短事务SKIP LOCKED领取、30秒token租约、事务外独立Inbox提交、有效token确认。处理已成功但确认未知允许去重重做；租约到期且已达到3次则DEAD等待人工核对，不假定业务未成功。每批最多10，无新服务/框架、自动rebalance、生产吞吐或公平性承诺。

恢复记录提交成功才提交原MQ位点，若记录失败仍seek原offset停止本批。payload为空或超过60KiB只留hash/元信息且直接DEAD，不允许重放；正常正文原样保存，不提供修改API。SQL死信不是RocketMQ原生DLQ。ADMIN元信息查看最多50条，不返回body；重放仅DEAD、有正文、至多3轮，UUID请求+actor+reason原子审计，重复同请求返回当前状态，不再增加预算；仍走同一Inbox/通知唯一键。

## 验证过程

已启动真实 `./mvnw.cmd -B -ntp -Pintegration -Dit.test=NotificationInboxIT,NotificationRecoveryIT -Dfailsafe.failIfNoSpecifiedTests=false verify`，targeted.txt为实际日志。尚未得到结果，不提前宣布通过。当前新增测试包括版本缺口恢复、毒消息上限、真实Broker失败提交位点及SQL死信重放、租约恢复、真实Spring方法鉴权；Day24七项同时回归。

历史限制继续保留：券EXPIRED、扫描公平性/HTTP全程截止、Day10/20池超时与释放失败、中危审计、单队列owner运维约束；测试注入不是实际kill JVM，个人学习复现与v0.1仍独立，v0.2/v0.3不移动。

首轮targeted.txt于15:01:37上海BUILD SUCCESS，2分25秒，Day24的7项与Day25首批5项共12项IT，0失败/错误/跳过，普通provider2/Trade5亦通过。随后补充V16历史升级、真实SQL提交后注入Error等待实际30秒租约恢复，以及审计失败/人工预算边界，未用第一批结果冒称新增测试已执行。

最新targeted-final.txt于15:05:27上海BUILD SUCCESS，2分53秒，NotificationInbox7+NotificationRecovery8共15项IT，0失败/错误/跳过，普通7项也通过。实际出现ORDER、POISON、T09、MIGRATION、CRASH、AUDIT、AUTH七组Day25事实；CRASH真实SQL提交后Error，不是真kill JVM；旧过期领取恢复用例另用SQL构造已过期fixture，不冒称它等待了实际租约，真实等待由CRASH用例提供。

在该编译快照后，另为V17恢复状态补充token/lease形状CHECK，并为重试前原正文加入存储hash校验；完整 `-Pintegration verify` 已启动full-integration.txt，最终以该完整结果为准，不提前标工程完成。管理员权限为真实Spring方法授权验收，尚无新增管理HTTP全链路或浏览器验收。失败/中止结果如出现继续保留，不以重试或跳过伪造绿灯。

## 本机完整验收（移交边界修正前，2026-12-15）

最终源码 `./mvnw.cmd -B -ntp -Pintegration verify` 于15:19:07上海BUILD SUCCESS，12分51秒。Trade121项IT（原113+本日Recovery8）、provider8项IT，均0失败/错误/跳过；普通Trade5/provider2项也通过。锁定MySQL、Redis、provider独立JAR、RocketMQ NameServer/Broker均真实参与。MySqlMigrationIT6项通过受限迁移账号V17升级，NotificationInbox7项与Recovery8项在该完整构建再次通过，包含最终CHECK和正文hash校验路径。

原始targeted.txt/targeted-final.txt/full-integration.txt分别是12项、15项定向和121项完整，不相加为新增用例，未混用编译快照。本轮未出现JUnit断言失败；预期SQL约束异常与旧测试库关闭后连接警告不等于JUnit失败数量。存储hash不匹配分支与跨实例旧owner返回竞态没有另做专门故障注入，不把SQL条件防护描述为已完成的多实例容量/竞态实测；实际租约恢复与提交后确认丢失已有上述真实测试。

本机必要检查通过，准备按三组正常提交推送，随后核验新的远程CI。本机无前端改动，未新增前端/浏览器验收；远程checks按实际结果记录。工程此刻尚未结项，不推进Day26。

## 提交与移交重读边界修正

三组已正常推送：版本/迁移ac0e12a、有限恢复与接口1cd415f、真实测试/过程报告1ec9d71ab12dd6ed0ba9a829f0580eb8cb25a041。Actions49487082755 raw API绑定1ec9d71；checks已成功，integration152344914612进入真实两轮。尚未将其记为最终源码通过。

复查发现实质边界：记录已移交SQL后，如果原Broker位点确认丢失，重读仍直接调用Inbox；故障已排除而记录已DEAD时，可能绕过人工重放审计直接生效。补充按topic/broker/queue/offset查持久移交记录、核对原正文hash，只确认不再执行Inbox，由SQL恢复流程独占该原投递的执行权；同时消费者入口显式拒绝外层事务，避免新分流路径在事务未提交时确认。

扩展真实Broker T09用例：先耗尽重试到DEAD，排除故障，再显式seek到原Broker offset强制重读；应保持DEAD、Inbox/通知0，再经原审计请求重放才通知1。显式seek是投递重现注入，不假称真实丢失网络ACK。handoff-fix.txt运行全部15项相关真实测试中。此前本机完整121项和两次定向是修正前快照，禁止把它们冒称已验证新增保护；修正后由相关定向及新的远程全量两轮核验，是否再跑本机完整以实际命令记录为准。

handoff-fix.txt于15:27:58上海BUILD SUCCESS，2分52秒，15项真实相关IT及普通7项全部0失败/错误/跳过。T09实际出现retainedRedeliveryCannotBypassDead=true，DEAD强制重读无副作用，审计后原样重放才通知1；仍真实执行版本缺口、预算、升级、租约、审计和方法权限用例。本机没有重复运行修正后的完整121项，不混用修正前完整结果；接下来新提交的远程全量两轮是最终必要验收。

## 最终源码远程完整验收与结项

边界修正[29026b4](https://github.com/JoeyXXia/trade-java/commit/29026b4)已正常推送。最终[Actions49488452883](https://github.com/JoeyXXia/trade-java/actions/runs/49488452883) raw API核对head_sha=29026b44811d229bff53a27e180aa795c5792243，attempt1、completed/success，15:49:58上海更新；checks152348911941与integration152349514556成功。原始jobs日志及[github-actions.json](../reports/day25/github-actions.json)已归档。

两轮真实Linux Docker完整集成每轮Trade121项（原113+Recovery8）、provider8项IT，均0失败/错误/跳过、BUILD SUCCESS，9分16秒/8分45秒；这是测试构建用时，不是性能或242个新增Trade用例。每轮NotificationInbox7/Recovery8均通过，ORDER、POISON、T09、MIGRATION、CRASH、AUDIT、AUTH七组事实各出现两次，新增retainedRedeliveryCannotBypassDead=true也两次，避免误用缺保护的旧提交。既有真实支付/关单、库存、退款履约和Outbox测试均包含在完整回归内。

checks含普通/HTTP、前端测试/构建/high审计门槛成功；实际审计仍有4项中危，不是零漏洞。本机没有新增前端或浏览器验收。修正前Actions49487082755也已completed/success，但只属于1ec9d71旧快照，不能拼入最终源码的两轮数量。本轮未观察到JUnit失败；逻辑复查发现的移交漏洞及后续实质修正仍完整保留，不能因旧测试绿色就省略边界验证。

Day25工程与必要验收完成。已实现的是通知版本水位、每原投递的SQL有限恢复/死信、管理员查看和审计原样重放，以及持久移交后Broker重读的执行权分流；不是RocketMQ原生DLQ、按eventId全局重试限流、通用订单状态投影或新增ORDER_CLOSED事件。原Outbox仍沿Day23无限退避，未知结果可能耗尽恢复预算，必要时人工核对；无全局顺序/新生产HA或容量、严格全程截止/扫描公平性证明。旧券EXPIRED、池超时/释放失败和审计中危等限制不被CI抹掉，个人学习复现、v0.2/v0.3、手册/PDF均独立保留。

仅补录结项文档后正常提交推送，不移动标签或强推；该补录SHA不是上述run的验证SHA。下一轮先核对新CI/在途工作再选Day26，本轮不开始Day26。
