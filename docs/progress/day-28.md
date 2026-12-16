# Day28：第四周核心验收（工程与必要验收完成）

2026-12-16上海，基线96010eb。读planning三份计划、Day1约束、Day27最终证据、Day14/21复盘、订单/库存/券/支付退款/消息表与相关IT；未找到适用AGENTS.md。原.gitignore、手册/PDF和build_handbook.py保留不归入本轮。Day27最终必要源码5a3fb73两轮132/provider8已成功；结项文档96010eb的Actions49748875326 checks153255111254在父POM解析阶段Central返回429，integration153255639042为skipped，不能当业务测试失败或通过。基线失败日志单独保留。

## 最小方案与审查分组

已有真实T01–T09相关IT、Day27 TCP故障与SQL恢复证据，没有统一运维对账脚本。本日只做三组：①scripts/sql/day28-trade-audit.sql单条只读查询，10类本地账本检查；②测试CoreAudit精确执行同一SQL，在真实HTTP下单及订单腐化负例、真实provider退款恢复/退货演示末尾核对；③核心证据矩阵、运行/版本条件、报告和入口。实际涉及SQL、CoreAudit、OrderCreationIT、RefundFlowIT、ReturnFlowIT和本日docs，不新增业务服务、DDL或依赖，不做Day29。

五项验收：非空正常交易10项检查零差异且前后事实不变；库存余额不符检出；金额明细不符检出且恢复后归零；T01–T09已有核心回归真实通过；最终源码CI通过后才创建不可移动工程v0.4。最可能失败边界是合法REQUESTED/CLOSING中间态和跨服务非同时快照，不能把“处理中”当业务失败，也不能用一份Trade快照证明provider全局一致。

SQL只检查当前Trade V18本地事实，返回聚合计数及orders_observed，不输出用户/地址/口令。库存按RESERVED明细求和；金额用DECIMAL计算；订单关联、券发行/归属、支付退款金额、已关闭资源和Outbox头部独立检查。零差异不证明没有漏掉的业务规则或空库验收，历史券EXPIRED、V15/V17历史基线等边界保留。operator脚本无UPDATE/修复；人为差异仅注入并恢复隔离Testcontainers库。

## 实际验证

待执行相关定向、完整回归及最终远程检查。v0.4暂不创建；个人学习清单/v0.1与工程里程碑独立，v0.2/v0.3不移动。不预填测试或性能结果。

实际定向：`./mvnw.cmd -B -ntp -Pintegration -Dit.test=OrderCreationIT,RefundFlowIT#providerSuccessWithDiscardedHttpResponseRecoversByQuery,ReturnFlowIT#timelineShowsCommittedRefundAndReturnWithOwnerIsolation -Dfailsafe.failIfNoSpecifiedTests=false verify`，16:11:06上海BUILD SUCCESS，2:26。Trade9项IT（OrderCreation7含新增2，Refund1/Return1）和普通Trade5/provider2均0失败/错误/跳过。created/restored/refund_recovered/returned四阶段10项均零差异、非空；负例stock/subtotal/lines各检出1，恢复后归零；targeted.txt保留。只声称真实终端与SQL/独立provider事实，不冒充新浏览器视频。

随后顺序执行完整`./mvnw.cmd -B -ntp -Pintegration verify`至full-integration.txt，结果尚待。源码/SQL未在构建中变更。v0.4候选说明已写，须本地核心及最终远程必要验收通过后再检查远端标签并创建，不把候选文档存在当发布。

本轮T03实际100梯度RESERVED25/INSUFFICIENT_STOCK75；200梯度RESERVED50/INSUFFICIENT_STOCK150；500梯度RESERVED112/INSUFFICIENT_STOCK29/POOL_TIMEOUT359，未用JUnit通过抹去359个失败请求。对应释放请求100/200/500均返回RELEASED（含幂等重复），500梯度112个唯一预占订单最终全部释放且余额对平。该并发/事务回归不是整站HTTP容量验收，仍不承诺500请求全部成功或历史池/释放问题已修复；工程标签即使满足不变量回归，也不是容量/可用性目标认证。

本机完整full-integration.txt于16:27:07上海BUILD SUCCESS，14:38；Trade134（原132+对账新2项）/provider8项IT及普通7项均0失败/错误/跳过。四个对账阶段和负例事实全部出现，所有源码/SQL与定向时一致。已从本次XML仅白名单提取IT测试名与结果，过滤混存的普通Test报告，合计严格核对134/8；首次导出计入5项普通Test而中止，修正仅报告提取过滤，不改测试数量/断言或重跑掩盖结果。core-evidence.json包含T01–T09逐用例入口、三项梯度与原始分类；不上传原XML/system properties/缓存。local-verification.json保留命令、时长和限制。

远端v0.4已查询为不存在；v0.2/v0.3原标签对象/目标记录在tags-before.json。准备按SQL、真实测试、证据说明三组正常提交；远程最终源码验收未知时不创建v0.4或标记本日完成。

三组已正常提交推送：efff9f1（只读SQL）、44af3b6（真实测试与负例）、9ab815329dee6e37f22d877d90efc8407c47812a（复盘/本机证据）。5个已测SQL/测试文件blob已与推送HEAD逐一核对一致。Actions49754054583的raw API head_sha实核为9ab8153，当前正在执行远程验收；不提前宣布完成或创建标签。

## 最终远程验证与工程版本

[Actions49754054583 attempt1](https://github.com/JoeyXXia/trade-java/actions/runs/49754054583)最终completed/success，raw API head_sha为9ab815329dee6e37f22d877d90efc8407c47812a，2026-12-16 16:56:51上海更新。checks153272301364与integration153273242044均成功。普通Trade5/provider2、前端9文件27项、构建/high审计门槛通过，仍4项中危。真实完整`-Pintegration verify`两轮，每轮Trade134/provider8项IT及普通7项，0失败/错误/跳过，实际11:31与10:50；134为原132加本日新2项，不是268项新增测试。

远程每轮Authorization5/OrderCreation7/Inventory14/Payment6/Closure8/Refund5/Return4/BrokerFailure4/Inbox7/Recovery8/OutboxRelay4/OutboxStore6均通过。created/restored/refund_recovered/returned四阶段10检查零差异各出现两次，负例stock/subtotal/lines各1并恢复也两次。T01–T09的本机逐用例索引与本次远程全量结果分开记录，5份已测SQL/测试blob与CI源码一致；没有把旧快照或仅文件存在当作通过。

远程两轮500梯度分别RESERVED125/INSUFFICIENT_STOCK375；这是托管runner本次实测，不证明本机359次POOL_TIMEOUT已消失或经过同硬件基准优化。对应原始分类完整留在github-actions.json及日志中。本机池超时、历史释放失败、后台已关闭连接日志和其余已知限制不因绿色CI抹掉，工程快照不是容量或可用性认证。

必要检查通过后才创建并正常推送工程标签[v0.4](https://github.com/JoeyXXia/trade-java/tree/v0.4)，实际创建时间2026-12-16 17:00:41上海，指向上述已验证9ab8153；远端annotated tag对象5be735ac614956738c152f264bc574dff7f1c1ad及peeled目标均已核对。v0.2/v0.3对象与事前记录一致，未移动或覆盖；tag-info.json为原始核对事实。标签后触发的新CI与本次main源验证run分开，不拼接结果，也不要求个人学习v0.1已完成。

事实入口：[本机验证](../reports/day28/local-verification.json)、[核心用例索引](../reports/day28/core-evidence.json)、[远程验证](../reports/day28/github-actions.json)、[标签核对](../reports/day28/tag-info.json)、[checks日志](../reports/day28/github-job-153272301364.txt)、[integration日志](../reports/day28/github-job-153273242044.txt)、[工程范围与演示](../releases/v0.4-engineering.md)。前文尚待/未发布是当时过程记录，本节为最终状态。

Day28工程与必要验收完成。实际新增只读对账SQL及测试/说明，未改运行时业务、DDL或依赖；未提前拆服务。结项报告和原始CI证据另一个正常提交归档，其文档SHA不冒称被9ab8153的上述run验证；源码标签仍固定在已测提交。零差异不是外部provider同时一致/历史连续或所有规则完整证明；4项中危、券EXPIRED、扫描公平性/在途HTTP截止、池超时释放限制、V15/V17历史基线等继续保留。个人复现独立；本轮只完成Day28，Day29未开始。
