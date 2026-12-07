# Day17：超时关闭仲裁（本地验收通过）

2026-12-04（上海）。基线8efd601；Day16本地与远程验收已归档。本轮只做Day17，不做退款、MQ、发货。原.gitignore与手册未跟踪文件保留，不纳入提交。

当前实现：提供方已提供原子OPEN/PAID/CLOSED与关闭墓碑，Trade有支付映射、唯一流水、PAID/券USED/Outbox。缺少超时关闭及未知恢复。

三组最小改动及文件：V11/order支付包ClosureStore、OrderClosure、ClosureSweep与PaymentSettlement；OrderClosureIT真实MySQL/独立JAR故障和竞争；前端状态兼容、运行说明及本报告。沿用锁定版本，无新服务/框架。数据库显式迁移，应用启动不迁移不清库。

五个可观察条件：提供方PAID获胜则TradePAID/USED且保留预占；提供方确认CLOSED后才释放券库存；提供方异常保留CLOSING并可原ID重试；重复关闭不重复释放；最后CLOSED写入失败回滚券和库存。边界为远程成功本地失败、支付回调与关闭并发、关闭先于迟到创建、账号已禁用仍需完成金融事实仲裁。

实现约定：创建15分钟后到期，每60秒扫描至多50个候选（包括CLOSING），逐个执行。固定意图在CLOSING本地事务持久化后才发HTTP；先请求close再GET同一ID查询终态。PAID凭据复用Day16签名校验和本地支付事务；CLOSED在用户/订单锁保护下释放券、调用库存释放、条件CLOSED，全部同一事务。RPC不占数据库事务。数据库未知、HTTP异常或非终态均不释放，下一扫描重试；单个失败不阻止其他候选。无数据库分页游标/退避/告警，有限扫描有积压饥饿风险，属于当前实现限制，不声称生产调度器。

普通verify已通过（compile.txt）。完整容器回归与前端验证进行中，最终结果待补。测试复制既有付款fixture以保留真实独立JAR/容器边界，未共享业务Repository，测试专用账户不等价于生产最小权限验收。无未经测量的性能结果。人工学习复现仍待本人完成。

首轮失败与修正：前端TS unknown收窄改为显式字符串；页面按钮负例改为检查按钮而非匹配说明文字；MySQL拒绝引用自增id的故障CHECK，改以独立买家buyer_id定位同一测试订单。保留frontend.txt、frontend-final.txt与backend.txt，不覆盖失败证据。前端最终25项已通过，修正后构建通过。容器最终复验待补。

## 最终本地结果

`./mvnw.cmd -B -ntp -Pintegration verify` 首轮完整回归（backend.txt）实际失败：Trade77项IT中1项测试初始化错误，非业务断言失败，其余76项通过；提供方8项IT及7项普通后端测试通过。修正仅测试故障CHECK后，`-pl backend/trade-service -Pintegration '-Dit.test=OrderClosureIT' verify` 定向复验7项通过，0失败/错误/跳过，包含新增扫描用例；证据closure-verified.txt。没有把首轮全量执行宣称BUILD SUCCESS，没有重跑无变更的其他用例。真实提供方JAR收款/close查询、两个独立MySQL、券库存释放及最后订单更新失败回滚均实际执行。

前端frontend-verified.txt中25项通过；frontend-retry.txt的vue-tsc/Vite构建通过。无真实浏览器人工检查、网络断连/延迟超时注入、长时间调度公平性或性能测量；503仅真实提供方数据库故障响应，不等价于网络超时。每60秒定时调度配置通过启动，扫描逻辑用例直接调用sweep，不声称等待实际60秒计时触发。关闭比赛本轮只观察一次实际竞争终态，两个确定性用例分别覆盖付款与关闭获胜。

开发库未注入故障，测试容器销毁后既有缓存的Spring上下文/Hikari会报告旧连接关闭警告，未将日志误判为跳过或成功指标。用户学习复现仍待本人完成；Day18未开始。远程CI待提交后核验，不以本地测试推断远程成功。

## 远程失败诊断（2026-12-07）

[Actions 47294703823](https://github.com/JoeyXXia/trade-java/actions/runs/47294703823)绑定bc52fac，checks失败、integration跳过。已读取真实作业日志：Unit and HTTP tests在Maven启动前因wget无法下载锁定的Maven 3.9.11发行包失败，未执行Java测试、前端门槛或容器回归。此结果不支持判断Day17业务断言失败，更不能宣称CI通过。摘录和作业证据见github-actions-initial.json。

最小方案分三组可审查动作：归档失败阶段与原提交；同代码重新运行既有工作流、不改依赖或业务；通过后补录准确SHA与作业结果。验收为Maven实际启动、checks成功、integration两轮真实回归成功、报告SHA一致。最可能失败边界仍是外部发行包下载与CI环境变化。GitHub连接器请求重跑返回403 Resource not accessible by integration；本机无gh CLI。没有安装CLI或提取凭据。此次真实诊断报告正常提交后会触发已有push工作流，以新报告提交为验收SHA，不冒充原失败run已成功；尚待核对最终结果。只收尾Day17，不推进Day18，也不改手册归档。

## 远程验收完成（2026-12-07）

[Actions 47767383596](https://github.com/JoeyXXia/trade-java/actions/runs/47767383596)绑定诊断报告提交 `30a7ffd41b0dd16349ac4f4d7725d1ed86a02faa`，最终completed/success，更新时间2026-12-07 15:02:40（上海）。checks及integration均成功。已读取integration实际日志：两轮分别Trade78项IT，0失败/错误/跳过，均BUILD SUCCESS，耗时4分10秒与3分35秒；包含修正后的7项OrderClosureIT。完整作业与日志摘录见github-actions.json。前端/审计门槛与Compose也在checks中通过；门槛成功不等于零漏洞。

原bc52fac的失败run仍保持failure，不篡改历史；本次相同业务代码重跑成功说明此前发行包下载失败未复现。没有升级依赖、修改wrapper或放宽测试。Day17工程与必要本地/远程验收现已完成，个人学习、网络超时和长期调度限制仍如前文保留。本轮只收尾Day17，Day18尚未开始；PDF v002归档是当时快照，不修改历史手册。后续补录提交本身不冒充本run验证SHA。
