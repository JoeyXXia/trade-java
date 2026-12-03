# Day16 支付接入

先按 day15-provider.md 初始化独立提供方数据库、显式迁移并启动 provider JAR；Trade 按原迁移工具显式执行至 V10，不由应用自动迁移。

Trade 启用 `database,payments` profiles。在启动进程环境设置 `PAYMENT_PROVIDER_URL`（本地默认 http://127.0.0.1:8081）与 `PAYMENT_PROVIDER_SIGNING_KEY_BASE64`（与提供方签名密钥相同，至少32字节随机值的 Base64）；不写入版本控制。只启用 database 时不要求配置支付密钥。

买家 GET `/api/orders/{id}/payment` 查询自己的状态，POST 同一路径模拟付款。付款金额取已提交价格快照，不接受客户端金额。页面 `/orders/{id}/payment` 可刷新查询，网络失败时保持结果未知，不宣告成功。再次 POST 复用 `pay_order_<orderId>`，提供方已收款则重取原凭据完成本地确认。

提供方凭据以原始 payload UTF-8 字节作为 POST `/api/payments/provider-callback` 的正文，头 `X-Provider-Event-Signature` 为 Day15 event-v1 签名。此路由不要求买家 JWT，签名是独立授权。变更 JSON 空白或字段顺序必须重新签名。重复同一完整凭据返回200；异金额/币种/意图或不同内容的重复事件拒绝。此日不实现提供方自动投递器，付款接口会同步消费返回凭据；关单仲裁与定时对账属于后续 Day。

Trade 不读写 provider schema；HTTP超时为2秒连接、5秒请求，异常不释放库存/券。不在本地数据库事务中等待 HTTP。回调验签/解析后才开启事务，用户→订单→支付映射/快照→券→库存预占的锁顺序，唯一账本、条件 PAID、券 USED 和 ORDER_PAID 原子提交。支付时保持 physical/reserved 不变，后续出库处理实物扣减。

根目录 `./mvnw.cmd -B -ntp -Pintegration verify` 使用真实 Docker；Windows 先 `. ./scripts/env.ps1`。完整回归与独立提供方 JAR/Trade 付款及503恢复闭环已本地通过，见 docs/progress/day-16.md；未做真实浏览器或网络超时故障注入。

