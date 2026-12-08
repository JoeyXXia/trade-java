# Day18：全额退款申请与对账（本地验收通过）

2026-12-07，上海。基线112ee4a，Day17必要本地/远程验收已归档；原.gitignore和本地手册不纳入本日。只做Day18，不做履约/退货验收、部分退款或MQ投递。

## 当前实现、最小方案与验收

已有订单支付账本、券USED、库存预占和独立提供方；缺少退款申请、账本与未知恢复。按总计划前四周模块化单体、服务独立数据库、显式迁移和金额字符串约束，分三组：provider V2/Refunds/Controller；Trade V12/RefundStore/Actions/Controller/Sweep及精确回调授权；RefundFlowIT真实独立JAR/两库/HTTP代理、运行手册及本报告。无新依赖/框架或版本升级。

五项验收：同单退款重试不重复扣款；金额币种与付款流水匹配；响应丢失后GET原退款恢复；伪造/重复回调没有额外业务效果；最后Outbox写失败回滚退款成功与库存释放。边界是远程成功本地未知、重复事件内容冲突、同支付换退款号、退款申请与未来发货竞争。

退款申请先本地保存REQUESTED，固定refund_order_ID；RPC在事务外，先GET查询，404才PUT。provider只接受自己账本全额及CNY，intent/payment唯一退款，成功凭据原文持久化并签名。Trade验签校验字段、订单/退款号/付款号/金额币种，成功时SUCCEEDED、释放未发货预占与REFUND_SUCCEEDED Outbox同事务；订单仍PAID，券仍USED，不增加physical。申请或未知阶段不释放。发货尚未实现，本日仅覆盖发货前退款；后续发货必须锁订单并拒绝已受理退款，发货后恢复实物要等待Day20退货验收，不能复用本日释放。

开始说明曾误将库存释放排除本日，进一步读取总计划后修正：发货前退款成功必须释放reserved，退款默认不退券。代码与测试按此规则实现，不把未实现履约当完成。

## 实际命令与环境失败

普通verify初次失败于沙箱回环连接（compile.txt），授权复验通过（compile-retry.txt）。容器首轮失败于Docker引擎未运行（backend.txt），没有进入退款业务验收。启动用户已安装的Docker Desktop并确认linux，没有安装软件或生成开发.env。完整真实集成重跑backend-retry.txt进行中，最终结果待补。

退款恢复扫描每60秒至多50条REQUESTED，逐条查询/重试；无公平游标/退避/死信，长时间失败可能阻塞后续，未测容量。提供方成功是本地模拟即时全额退款，不是真实银行到账。人工学习清单单独保留；无性能结果或远程CI成功推断。

## 最终本地验收

2026-12-07 16:10:00（上海）完整 `-Pintegration verify` BUILD SUCCESS（backend-retry.txt）：Trade83项IT、provider8项IT、7项普通后端测试，共98项，0失败/错误/跳过。包含新增RefundFlowIT5项，真实provider JAR和独立MySQL、HTTP代理在远端提交后丢弃响应、随后query/sweep恢复原退款号，证据日志DAY18行。没有将失败的compile.txt/backend.txt当成功。

后续审查收紧schemaVersion为32位整数1，避免超大整数intValue截断；加入4294967297合法签名负例，定向RefundFlowIT最终5项再次通过（refund-final.txt）。此末次修改仅涉及退款事件输入校验，不声称修改后重新执行了完整98项；定向复验也包含普通Trade测试与打包。没有新增前端功能，因此本轮未重跑无变更的前端用例；远程CI状态待推送后核验。

用例覆盖：并发全额退款同账本与一次释放；签名/金额/币种/schema负例、重复回调；跨买家404与管理员403、未支付拒绝、provider拒绝部分退款；Outbox末尾故障回滚库存和SUCCEEDED；真实成功响应丢失后REQUESTED保留预占并由原号查询恢复。退款后订单PAID、券USED、physical不变，reserved释放。没有发货后退款/退货验收、跨进程崩溃注入或长时间定时调度实测；sweep由用例显式调用，不冒充等待60秒触发。HMAC仍是本地模拟单密钥协议，不是真实支付接入。

运行方式见day18-refunds.md，原始日志在docs/reports/day18。Day19未开始；手册及历史PDF不改，本人学习复现状态保留。

## 远程验收补录（2026-12-08）

本轮仅收尾Day18，不推进Day19。当前退款申请/验签/查询恢复已有本地证据，最小动作分为作业核对、证据归档、正常提交推送三组。涉及本报告、docs/reports/day18/github-actions.json与计划进度入口；不改业务或框架。验收为run绑定正确SHA、checks/integration成功、两轮实际容器BUILD SUCCESS、报告与远端一致。主要边界是连接器瞬时失败与把旧提交证据归属到新提交，已按真实run交叉核验。

[Actions 47779054265](https://github.com/JoeyXXia/trade-java/actions/runs/47779054265)绑定 `12e2fc06c2ebfc01685a1f56bb7de79981618d6f`，最终completed/success，更新时间2026-12-07 16:28:37（上海）。checks/integration均成功。集成日志两轮Trade83项IT、0失败/错误/跳过，均BUILD SUCCESS，耗时5分02秒、4分21秒；每轮RefundFlowIT5项通过，并有真实提供方提交退款、丢弃HTTP响应、查询/sweep恢复的DAY18证据行。详见github-actions.json的作业步骤与日志摘录。

checks包含Compose配置、普通测试、前端测试/构建与high审计门槛；通过不等于零漏洞。首次作业/日志读取遇连接器传输失败，重试成功；不因查询失败推断CI失败，也不凭本地结果推断远程成功。本次远程整套回归包含最后schemaVersion范围修正，消除先前仅定向复验的远程验证空缺。

实现58aef62、测试5d59a2a、报告12e2fc0已交付；此补录只归档证据，不能把补录提交本身宣称为上述run已验证SHA。Day18工程与必要验收完成，Day19仍未开始，个人学习、长期调度/生产退款和发货后流程限制不变。历史PDF与本地手册不改。
