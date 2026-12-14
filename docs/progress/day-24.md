# Day24：Inbox与通知副作用

最新状态（2026-12-14）：Day24工程与必要验收已完成。本机完整一次与远程完整两轮均Trade113/provider8项IT，0失败/错误/跳过。下文保留初始阻碍与失败过程，最终结果见末节。Day25未开始，个人学习复现仍独立待完成。

2026-12-14上海，当前代码基线bac460a。Day23已有完整验收，Day24未完成，不推进Day25。原本地手册、PDF及.gitignore保持独立。

## 当前实现与最小方案

已阅读三份planning计划、Day1约束、RocketMqTransport、OutboxConfiguration及真实测试fixture。现有生产端支持稳定eventId、六类共同信封及租约重投；LitePull为Assign手动提交，无业务消费者。

最小方案分三组独立审查：①显式迁移与Inbox/通知事务（consumer+eventId唯一，通知业务键唯一）；②复用LitePull，提交SQL之后才提交对应队列下一offset，失败不越过；③真实MySQL与Broker验收、运行说明和交付报告。只做本地通知账本，不发送邮件/短信，不引入框架，不做Day25死信/乱序状态机。

涉及messaging中的通知处理与消费适配、迁移、真实IT，以及本报告/运行说明。五项验收：重复相同eventId无额外效果；同业务换eventId仍只有一条通知；事务末尾失败时Inbox和通知均回滚；SQL成功但位点未确认后真实重读不重复副作用；失败队列不越过失败消息提交offset。主要边界是msgId代替eventId、先提交位点、跨事务记Inbox、并发唯一冲突及poll批次失败后误提交更后位点。

## 本轮实际阻碍

`docker info --format '{{.OSType}}'`失败：dockerDesktopLinuxEngine命名管道不存在。尝试启动用户已安装的Docker Desktop（隐藏窗口）后复查仍同样失败，未安装软件/改引擎设置。真实引擎验收尚未执行，不作跳过成功处理。

`git ls-remote origin refs/heads/main`失败：Git配置的127.0.0.1:7890代理无法连接。当前远程最新历史尚未核对，禁止据本地tracking引用推断远端一致、提交推送或覆盖远端。将先保留准备工作，续轮恢复环境后实施并真实验收；Day24不标完成。

单次命令禁用代理后再试 `git -c http.proxy= -c https.proxy= ls-remote origin refs/heads/main`，仍失败：Could not resolve host github.com；未修改持久Git代理配置。Docker实际安装路径为用户目录AppData/Local/Programs/DockerDesktop，已从此路径尝试隐藏启动；不能将Program Files路径不存在的初次检查当作启动成功。

随后经授权的沙箱外只读复查成功：origin/main实际为bac460a2e9765d83f55a30db9ddad785af11e59f，与本地相同。因此网络失败属于此前受限执行环境，远端基线已核对；Docker同轮仍报引擎命名管道不存在，真实验收阻碍尚存。

## 用户要求复查后的环境状态（2026-12-14）

再次授权执行 `docker info --format '{{.OSType}}'` 已返回 `linux`，同轮 `git ls-remote origin refs/heads/main` 成功返回bac460a2e9765d83f55a30db9ddad785af11e59f。此前引擎不可连接与GitHub连接阻碍已恢复；受限沙箱内Docker仍可能permission denied，后续真实验收需在获授权的执行环境进行。这只是环境复查，不是Day24业务验收成功，Day24仍未完成。

额外容器冒烟尝试 `docker run --rm --network none mysql:8.4.13 mysqld --version` 发现本地无该tag，进入拉取但尚未完成；已主动中止，不记容器启动成功。后续正式验收仍应使用deploy/versions.env中的tag+digest锁，不以此次tag拉取替代锁定镜像验收。

## 实施与实际验证过程

本轮重新核对origin/main=bac460a、Docker返回linux，无业务在途改动，开始实施。三组实际文件：V16__notification_inbox.sql与NotificationInbox；NotificationConsumer/InboxConfiguration；NotificationInboxIT与day24-inbox运行说明/报告。V16仅新增表/约束，无升级依赖、账号扩权、自动迁移/seed/清库；原手册/PDF与.gitignore未归入修改。

通知副作用为Trade同库站内账本，只有ORDER_PAID产生PAYMENT_RECEIVED，其他五种已知合法事件只记录Inbox。consumer常量order-notifications-v1与eventId组合唯一；原正文hash不一致拒绝；通知(order_id,kind)唯一防换事件号重复。收件人取本地订单buyer，不信任消息用户。SQL自身事务提交返回后才提交下一offset，拒绝外层事务；Assign单队列显式owner，失败seek失败offset并停止本批。仅database+messaging+inbox显式开启真实调度，缺配置不自动猜队列。

受限环境普通verify停在HTTP测试，已中止，unit.txt不是成功结果。随后授权运行真实 `-Pintegration -Dit.test=NotificationInboxIT -Dfailsafe.failIfNoSpecifiedTests=false verify`，inbox-it.txt首轮Trade6项、1失败/3错误/0跳过，BUILD FAILURE。普通provider2/Trade5通过，实际MySQL/Broker已启动并迁移到V16，不将环境就绪当业务通过。

首轮三类问题：测试构造第二个同订单ORDER_PAID时被原Outbox(order_id,event_type)唯一约束拒绝，改为消费测试独立新eventId信封，不改生产者约束；CREATE TRIGGER受真实MySQL二进制日志SUPER限制，改用临时CHECK约束注入通知DML失败并finally删除，未扩权；位点异步持久RPC尚未可见就即时断言失败，改由独立reader有界读取Broker位点，不用内存值冒充持久成功。生产SQL/位点提交语义保持；此前已补充的实际Scheduled配置测试在首轮编译后加入，因此首轮6项不声称包括该用例。最新快照应7项，结果以实际复验日志为准。

已启动最新7项定向复验inbox-retry.txt，暂不宣布完成或提交。T09本日仅确认丢失重投部分，死信重放属Day25；单owner需运维保证、错误消息阻塞队列、无外部通知API/页面、无新增浏览器/性能/HA声明。历史限制与个人学习复现清单继续独立保留。

最新定向复验于15:20:15上海BUILD SUCCESS，用时1分10秒，NotificationInboxIT7项及普通provider2/Trade5项全部0失败/错误/跳过。实际出现SCHEDULE、OFFSET、ROLLBACK、UNIQUE、CONCURRENT与T09日志，包含新Spring三profile调度入口。其后仅补充生产端seek本身失败则阻止后续poll的保护；最终源码完整 `-Pintegration verify` 已启动，full-integration.txt记录，不用较早定向结果冒称新增保护已完整验收。

补录核对：基线bac460a的后续Actions48749805968已failure；checks149862462052明确在Maven3.9.11引导下载三次wget失败，单元/前端未执行、integration跳过，见base-ci.json。不是业务断言失败，也不抹去0d0a862已有完整证据。Day24必须由新完整结果与后续CI核验，不宣称基线补录CI成功。

## 最新本机完整验收（2026-12-14）

最终源码 `./mvnw.cmd -B -ntp -Pintegration verify` 于15:32:51上海BUILD SUCCESS，11分11秒。Trade113项IT（原106+本日7）、provider8项IT，均0失败/错误/跳过；普通provider2/Trade5项也通过。实际锁定MySQL8.4.13、Redis7.4.12、provider独立JAR、RocketMQ5.3.1 NameServer/Broker均参与；V16经MySqlMigrationIT受限迁移账号验收，未扩权限。见full-integration.txt。

本轮完整日志再次包含七项NotificationInboxIT成功、实际Spring调度、SQL失败原子回滚、六线程重复/换号唯一、原ID不同正文拒绝、SQL提交后跳过位点确认并真实新reader同offset/body重读、通知仍一条、独立reader确认Broker位点，以及错误信封回退/后续通知未执行。新增seek失败停止后续poll保护纳入本次构建；未声称另行制造了底层seek RPC故障。

本机必要检查通过，准备按三组正常提交并推送，随后核验远程真实CI；远程结果此刻仍待，不提前宣布Day24结项。前端无修改，本机本日未重新跑浏览器/前端测试；远程前端检查按实际新run结果记录。旧unit中止及首轮6项失败均保留，定向7项与完整113项不是可相加的新增用例。

## GitHub交付与远程核验过程

三组提交已正常推送main：契约/事务[f28370e](https://github.com/JoeyXXia/trade-java/commit/f28370e)、消费接线[6342b3b](https://github.com/JoeyXXia/trade-java/commit/6342b3b)、真实测试及报告[5745aee](https://github.com/JoeyXXia/trade-java/commit/5745aee)。第三组完整SHA为5745aee48f0c703f0ffd9a623711d4e5fd03d33d。提交前fetch仍为bac460a；没有强推、空提交或标签移动。原始Maven日志含其自身的行尾空格，diff检查明确排除原始txt证据，代码/文档检查通过，未为格式检查改写原始日志。

[Actions49239641925](https://github.com/JoeyXXia/trade-java/actions/runs/49239641925)第一次checks151482774116成功（普通/HTTP、前端构建及high审计门槛）；integration151483330432在Maven3.9.11引导wget下载三次失败，真实集成步骤跳过，不记两轮通过。原日志github-job-151483330432.txt保留。没有修改依赖、重试预算或业务断言。

GitHub连接器重跑接口403 Resource not accessible by integration，随后其读取也有传输错误；改用项目既有GitHub认证的官方API重跑失败作业，HTTP201成功，凭据不输出/保存到报告。attempt2 raw API核对head_sha=5745aee48f0c703f0ffd9a623711d4e5fd03d33d，checks151492975521成功；integration151492974016已通过Docker/独立MQ部署与Maven引导，进入两轮真实集成测试。此刻仍in_progress，后续以实际完成状态和日志核验，不把重跑获准当验收通过。

## 最终远程完整验收与结项

Actions49239641925 attempt2已completed/success，raw API核对head_sha=5745aee48f0c703f0ffd9a623711d4e5fd03d33d，checks151492975521与integration151492974016成功。原始jobs日志已本地归档，结构化摘要见[github-actions.json](../reports/day24/github-actions.json)，本机过程及最终结果见[local-verification.json](../reports/day24/local-verification.json)。

远程真实Linux Docker两轮每轮Trade113项IT（原106+NotificationInbox7）、provider8项IT，均0失败/错误/跳过、BUILD SUCCESS；用时7分20秒、6分58秒，是构建测试用时，不是性能指标或新增226个Trade用例。每轮均实际出现SCHEDULE、OFFSET、ROLLBACK、UNIQUE、CONCURRENT、T09六组事实。重复eventId/换号、hash冲突、真实SQL失败回滚、六线程并发、实际Scheduled入口、提交后丢失位点确认的新reader同offset/body重读且通知一条、失败消息回退不越过等均已核验。两轮现有交易测试也通过；没有以旧快照或定向结果拼接全量成功。

checks包含普通/HTTP、前端构建与high审计门槛成功，不声称零漏洞或本机新增浏览器E2E。保留首轮Maven引导失败及连接器403/传输错误；重跑只恢复必要CI，没有改变生产约束、引擎版本或测试断言。

Day24工程与必要验收完成。仅落地Trade本地站内通知，没有邮件/短信/新服务、通知查询API或页面；仍无自动rebalance/分布式owner锁、有限重试/DLQ、跨队列全局顺序、生产容量或HA证明。T09死信重放、错误消息处理留Day25，不能因本次重读成功宣称这些已完成。既有历史限制、个人学习清单、v0.2/v0.3及手册/PDF保持独立。后续结项文档提交不是上述run验证的SHA，不能偷换验证对象。
