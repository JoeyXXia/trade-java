# Day18 全额退款

沿用Day16/17的独立provider和Trade database,payments配置，使用相同环境签名密钥。显式执行provider V2与Trade V12迁移后启动；应用不自动迁移或seed，不共享schema。

买家POST `/api/orders/{id}/refund` 仅传订单路径（无客户端金额）；GET同路径查询本地退款状态。对象归属检查仅允许本人，未支付409，未申请GET404，金额从本地支付流水取得。一次订单只允许一笔全额退款，退款ID固定refund_order_ID；重试原订单，不创建新ID。没有本日退款页面，后续时间线按计划加入。

REQUESTED先落库再调用provider。GET `/api/provider/refunds/{fixedId}` 有成功凭据就验签落地；404则PUT同ID，正文intentId、paymentId、amountCents、currency均取服务端事实。provider退款不改变原PAID支付意图；独立退款表一笔支付仅一笔退款。错误金额/币种/付款号或换退款号拒绝。

回调POST `/api/payments/provider-refund-callback`，头X-Provider-Event-Signature，正文为原始event-v1 payload字节。字段eventId/schemaVersion=1/eventType=REFUND_SUCCEEDED/refundId/orderId/paymentId/amountCents/currency/refundedAt。字段严格检查，不能重序列化正文后复用旧签名。无JWT回调仍要求独立HMAC。

已签名且匹配的成功事件使退款SUCCEEDED，释放未发货库存预占、写Outbox同事务；physical不变，订单仍PAID，券USED不退。失败保持REQUESTED/原预占，60秒扫描或再次POST原订单恢复。不要手动将未知当失败再退款，也不要依据前端超时释放库存。发货后退货流程本日未实现。

根目录真实Docker回归：`./mvnw.cmd -B -ntp -Pintegration verify`。RefundFlowIT用真实provider JAR、两个MySQL和HTTP代理丢弃已成功响应，之后原退款号查询恢复；代理只对测试fixture使用，不在开发库注入约束。已有provider工具能对新路径签名；未新增费用或真实支付接入。
