# Day19：出库发货与签收（本地验收通过）

2026-12-08上海，基线f89e4be，Day18本地与远程验收已归档。原.gitignore与本地手册保留，PDF不动。只做Day19，不做退货验收/完整Vue时间线、MQ投递或新服务。

## 当前实现与最小改动

已有订单PAID、退款REQUESTED/SUCCEEDED、库存RESERVED及服务端计价；缺少履约。遵守模块化单体、本地事务、显式迁移、库存0<=reserved<=physical、退款默认不退券、服务独立数据库等约束。

三组独立审查改动：V13履约头/事件/退款return_state/库存SHIP约束，InventoryReservations.ship；Fulfillment应用服务/Controller与RefundStore发货后分支；FulfillmentIT真实MySQL/独立provider JAR、此报告与运行说明。无新框架/服务/版本升级。

五项观察验收：发货只减少一次physical与reserved；退款先受理禁止发货；发货先完成退款不直接恢复physical；重复签收无额外事件；最后Outbox失败回滚所有SKU、履约和审计。最易失败边界是退款/发货锁顺序、重复物流eventId跨单复用，以及远端退款已成功但本地尚未确认。

运营ADMIN/OPERATOR拣货和发货，买家仅查本人履约/确认签收。服务端生成固定CF_SIM_订单号，不接真实物流。订单保持PAID，履约NOT_PICKED/PICKED/SHIPPED/DELIVERED独立；库存RESERVED到SHIPPED，多SKU升序锁定并条件减少physical/reserved、增加版本和写SHIP审计。物流事件主键与每单kind唯一，发货/签收Outbox同事务。

所有退款申请与发货在买家/订单锁下串行，发货检查任何已受理退款；发货先赢则退款return_state=PENDING，成功后跳过发货前预占释放。Day20尚未实现退货验收，当前绝不恢复physical。券仍USED，订单付款事实不逆转。没有新退款页面，完整时间线按Day20计划处理。

## 验证

普通verify通过（compile.txt）。完整 `./mvnw.cmd -B -ntp -Pintegration verify` 使用真实Docker、MySQL及provider JAR进行中（backend.txt），最终结果待核对；不把进行中或跳过当成功。无性能测量、真实物流或人工学习复现声明。

## 最终本地验收

2026-12-08 16:15:30（上海）完整 `-Pintegration verify` BUILD SUCCESS（backend.txt），Trade89项IT、provider8项IT、普通后端7项，共104项，0失败/错误/跳过。FulfillmentIT当次6项，真实MySQL与独立provider JAR覆盖重复出库签收、退款先受理、发货后退款待退货、退款/发货竞争、Outbox末尾回滚、权限及物流eventId跨单复用。

审查发现获取订单锁前的非锁定买家查找可能已建立RR快照，履约及重复事件读取改为FOR UPDATE当前读；本人查询履约采用普通事务以支持锁定读。新增并发同事件发货重试，定向 `-pl backend/trade-service -Pintegration '-Dit.test=FulfillmentIT' verify` 最终7项通过（fulfillment-final.txt），0失败/错误/跳过。没有观测到旧实现断言失败；这是审查修正，不编造失败实验。末次修正后只定向复验相关测试，不冒充再次跑完104项。

没有前端改动，本地未重复运行既有前端测试；远程CI待推送核验。多订单高并发、数据库死锁重试、生产吞吐及真实物流回调未测，偶发事务冲突可回滚后重试，不宣称无死锁。模拟履约Outbox已落库，但MQ relay和全套未来消费契约不在本日。发货后退款的return_state=PENDING为后续验收恢复点，本日没有退货验收入库或页面时间线。个人学习复现状态保持独立。

原始日志保留容器销毁后旧上下文Hikari/Redis重连警告；不将其当业务失败或性能指标。运行说明day19-fulfillment.md；Day20未开始，历史PDF和本地手册未改。

## 远程验收补录（2026-12-09）

本轮只收尾Day19，不推进Day20。当前拣货/出库/签收与退款竞争已有实现及本地证据，最小方案分作业核验、证据归档、正常提交三组；涉及本报告、github-actions.json与计划入口，不改业务。验收为正确SHA、checks/integration成功、两轮实际容器日志通过、推送远端一致。主要失败边界是证据归属混淆或仅凭工作流配置推断测试运行，已通过日志交叉核对。

[Actions 48018341947](https://github.com/JoeyXXia/trade-java/actions/runs/48018341947)绑定 `5150cc949d7e7ab55899c478a44d7249ca326eb3`，completed/success，更新时间2026-12-08 16:28:03（上海）。checks/integration均成功。integration实际日志两轮Trade90项IT，0失败/错误/跳过，均BUILD SUCCESS，耗时4分13秒、3分46秒；每轮FulfillmentIT7项通过。见docs/reports/day19/github-actions.json的作业步骤及日志摘录。

本地首轮89项Trade IT与远程90项的差异来自后续新增的并发同事件发货用例；远程整套回归已包含当前读修正和最后7项履约测试，补齐原先只定向复验的整套验证。checks同时通过普通测试、Compose配置及既有前端测试/构建/high审计门槛；门槛通过不等于零漏洞或生产容量达标。

实现a08b647、测试a6859ff、原报告5150cc9的必要工程与验收现已完成；补录文档提交不能冒充本run验证的代码SHA。个人学习、真实物流、多订单高并发与死锁重试等原有未测项保持不变。Day20尚未开始，发货后退款仍须等待退货验收后恢复实物；历史PDF/本地手册及其他项目不动。
