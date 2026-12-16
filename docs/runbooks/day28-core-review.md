# Day28：单体核心对账与演示

本日整理第四周单体工程，Trade保留订单/库存/券/履约，payment-simulator仍独立进程与存储。没有inventory-service拆分，没有共享provider实体Repository或跨库JOIN。实际结果见[Day28报告](../progress/day-28.md)；[工程版本说明](../releases/v0.4-engineering.md)只在必要验收通过后对应工程标签。

## 只读对账

原始脚本为[scripts/sql/day28-trade-audit.sql](../../scripts/sql/day28-trade-audit.sql)，适用Trade V18。它是一个SELECT，返回10个check_name的violations及orders_observed，不修复数据、不输出地址/用户/凭据。一个坏订单可能同时触发多项，不能把计数相加当作坏订单总数。orders_observed=0的零差异不构成交易验收。

|检查|计数含义|
|---|---|
|stock_reserved|库存reserved不等于该SKU当前RESERVED明细之和的SKU数|
|snapshot_subtotal|金额快照小计与固定单价乘数量之和不符的快照数；计算使用DECIMAL|
|order_core_links|真实订单缺少本人金额快照/预占头/幂等映射的订单数|
|order_line_quantities|真实订单金额SKU与预占SKU不双向匹配或数量不同的订单数|
|coupon_issued|发行计数不等于领取记录数的活动数|
|reserved_coupon_snapshot|RESERVED券与本人金额快照不匹配的券数|
|payment_snapshot|PAID缺少付款记录，或已有付款记录与订单状态/金额快照不符的订单数|
|refund_payment|本地退款与付款ID/金额不匹配的退款数；REQUESTED本身不是差异|
|closed_resources|CLOSED仍持有预占/已使用券或非RELEASED明细的订单数|
|outbox_header|消息id、订单/aggregateId、类型、version与本地账本不符的事件数|

不是完整消息契约校验器、余额流水全链重建或历史完整性证明。它不要求PENDING Outbox/未消费消息立刻归零，不把CLOSING/REQUESTED直接判失败。过去V15/V17归一化与MAX水位基线不能证明历史消息连续，旧数据差异应记录和解释，不能改SQL掩盖。券过期释放仍可能AVAILABLE的既有限制也不会因本脚本零差异而消失。

先用既有迁移info/validate确认目标版本；SQL不替代迁移校验，缺表/列报错不能算零差异。订单关联检查仅针对真实trade_order；V6允许的可信逻辑预占ID不自动判作孤儿，仍需按调用来源排查反向归属。

在主库使用现有只读连接，以REPEATABLE READ一致性快照运行。以下只适用于已经配置好mysql客户端和只读login-path的环境；不负责安装软件或创建账户，凭据不写命令行/仓库：

```powershell
$session = @(
  'SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ;'
  'START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;'
  (Get-Content -LiteralPath scripts/sql/day28-trade-audit.sql -Raw)
  'COMMIT;'
) -join "`n"
$session | & mysql --login-path=commerceflow-audit --database=commerceflow_trade --batch --raw
if ($LASTEXITCODE -ne 0) { throw '对账查询未成功，不把无输出当零差异' }
```

也可在既有内部SQL客户端使用同等只读事务。大库可能全表扫描，未测容量、执行计划或运行时延，不宣称在线低成本；长快照会保留旧版本，应由运维控制窗口。SELECT权限仍须由连接账号保证；测试的readOnly事务配置不是权限隔离证明。

非零先保存计数、数据库版本和观察时刻，再按check_name定位。用原业务入口/提供方查询/恢复账本审计处理，不通过手工UPDATE订单、库存或DEAD结果“修好”。Trade快照不能与另一个provider查询合成分布式同时快照；提供方对账通过原可信API和独立账本证据判断未知结果，禁止跨服务表JOIN。

## 可观察复现

```powershell
. ./scripts/env.ps1
$env:MAVEN_USER_HOME=Join-Path (Get-Location) '.tools/maven-user'
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=OrderCreationIT,RefundFlowIT#providerSuccessWithDiscardedHttpResponseRecoversByQuery,ReturnFlowIT#timelineShowsCommittedRefundAndReturnWithOwnerIsolation' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
./mvnw.cmd -B -ntp -Pintegration verify
```

CoreAudit测试工具执行运维脚本的原文件，以只读RR事务查询真实MySQL。非空HTTP下单前后事实一致；仅在隔离测试库注入满足DDL但不满足业务账目的库存/金额差异，脚本检出后finally恢复，随后归零。退款真实provider已提交而响应丢失时不释放未知结果；原退款号查询恢复后对账。退货路径经历真实支付、发货、退款与验收后再对账，physical只恢复一次、reserved为零。终端演示不冒充本日浏览器录屏，既有Day20浏览器材料保留原时间。

## T01–T09证据入口

本表指向可运行用例，成功与否必须再核对本次原始日志和源码SHA，不能只看表格或测试类存在。

|项|代表用例/解释|
|---|---|
|T01|AuthorizationIT persistedOrderOwnerControlsAccessNotCallerSuppliedUserId；OrderCreationIT keyIsScopedToBuyerAndHttpCannotForgeMoneyOrOwner；RefundFlowIT wrongOwnerUnpaidAndProviderPartialRefundAreRejected|
|T02|OrderCreationIT sameKeyConcurrentCanonicalRequestsCreateOneOrderAndChangedRequestConflicts，结果与幂等映射同事务|
|T03|InventoryReservationsIT contentionGradientsReconcileCommittedFacts 参数100/200/500；余额与流水断言，逐项保留POOL_TIMEOUT和释放结果，不写成QPS/同时活跃线程数|
|T04|OrderCreationIT secondSkuInsufficientRollsBackOrderCouponPriceInventoryAndKey 与 outboxFailureRollsBackAllPreviouslyWrittenFacts|
|T05|PaymentFlowIT forgeryWrongAmountCurrencyAndUnsupportedLateEventHaveNoEffect、finalWriteFailureRollsBackThenSameEventRecovers；付款不再次扣physical|
|T06|OrderClosureIT paymentAndClosureRaceConvergesToProviderWinner、unknownProviderFailureKeepsClosingAndHoldsUntilRetry；未知不能释放|
|T07|RefundFlowIT concurrentFullRefundOnceKeepsPaidAndUsedAndReleasesOnlyReservedStock；ReturnFlowIT concurrentReturnRestoresPhysicalExactlyOnceAndKeepsReservedZero|
|T08|BrokerFailureWindowsIT committedOutboxBeforeWireSendRecoversWithOneDelivery、sendAcceptedBeforeMarkDuplicatesButConsumerEffectRemainsOne|
|T09|BrokerFailureWindowsIT生产oneway请求丢失/同步API响应丢失对照；NotificationRecoveryIT realBrokerDeadLetterReplayKeepsIdentityAndSingleBusinessEffect|

T08/T09用真实Broker和MySQL；Error边界不是真kill，oneway提交没有可供丢弃的同步响应。默认commit请求丢失与显式同步OffsetStore响应丢失必须分别讲解，见[Day27](day27-broker-failures.md)。Inbox/通知本地事务和唯一键保障本地效果，不等于传输exactly-once，更不是跨库ACID。

T03梯度是既有真实库存业务/事务并发实验，不是整站HTTP吞吐基准。POOL_TIMEOUT是明确分类的失败，不能从JUnit通过推出所有请求成功、容量目标达成或历史释放失败已解决；原始分类和最终余额断言须一起阅读。

本轮不做Day29服务边界改造。工程版本只表示已验收的单体快照；个人学习亲自复现、v0.1和面试闭卷解释独立保留。
