# Day28：第四周核心验收（进行中）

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
