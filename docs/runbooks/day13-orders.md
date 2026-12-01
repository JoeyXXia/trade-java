# Day13：幂等创建订单

前置为database profile和显式V9迁移：先停旧JAR、构建，按既有scripts/migrate-day2.ps1流程应用迁移，再启用应用。默认健康profile仍不连接中间件。没有启动seed、默认买家、自动发券/加库存或自动清库；请显式准备商品、库存和可选领取券。今日不接支付或MQ。

## API与边界

POST /api/orders，仅BUYER，必须带Idempotency-Key头，8–128位ASCII字母/数字/下划线/连字符，首次201、同请求成功重放200；同键不同规范内容409 IDEMPOTENCY_CONFLICT。GET /api/orders/{id}仅订单所属BUYER，其他买家404；ADMIN/OPERATOR也无买家订单入口权限。

```json
{"pricing":{"items":[{"skuId":"1","quantity":2}],"couponClaimId":null},"receiver":"自己填写的收件人","address":"自己填写的收货地址"}
```

SKU/券/订单ID、金额均使用字符串，数量为整数，规则沿用Day12。客户端不提交buyerId、orderId、商品价格、应付、运费或订单状态，未知字段400。收件人1–64字符、地址1–500字符，首尾strip后进入摘要和快照。前端不可决定最终价格，服务器重新验证MySQL可售价与库存。

幂等命名空间是(认证用户,CREATE_ORDER,key)，不同买家可用同字符串键。同一购物意图必须一直使用同键；SKU按ID升序规范化，输入逆序和首尾空格不产生新意图，数量/券/收件人/地址变化均改变摘要。摘要为规范JSON的SHA-256，不含客户端金额，不把摘要当加密。

成功映射保留，无自动过期/清理。失败全部回滚，不保存失败结果或占位幂等记录；因此确定失败后同键可以重新尝试，甚至更改内容。HTTP结果未知时必须原键原内容重试，不依靠404查询判断原请求绝不会稍后提交，也不自动更换key。

## 本地事务与锁序

OrderService.create是注入Bean上的@Transactional入口；PricingService.reserve和InventoryReservations.reserve经各自代理以MANDATORY加入同一事务。先排他锁当前有效BUYER，再查幂等记录当前锁定读；相同用户的请求串行化，避免共享锁升级。创建trade_order获取生成ID→权威价格/券预占→库存预占→幂等映射→Outbox，任一步异常全部回滚，不捕获后强行提交。

计价在库存之前，活动→领取→全部商品父行升序→SKU升序，库存再锁预占头和库存行；所需目录锁由同事务保持。固定顺序不保证任意未来混合事务绝不死锁；没有自动无限重试。失败产生AUTO_INCREMENT间隙正常，不能用连续ID判断丢单。

trade_order保存买家、收件人与地址快照、创建时间和PENDING_PAYMENT。订单明细及金额复用price_snapshot/price_snapshot_line，避免再复制一套可分歧金额。当前协调层保证每个真实订单都有同买家价格/库存预占及一次Outbox；Day9/12的内部逻辑预占表仍支持独立实验，不回填伪造历史订单，也未对其追加破坏旧实验的强制订单FK。

order_request主键与order_id唯一键保护映射；trade_outbox的event_id和(order_id,event_type)唯一。Outbox保存ORDER_CREATED、schemaVersion=1、aggregateId/version/occurredAt/traceId及CNY应付快照，不包含地址或令牌。事件保持PENDING，仅证明业务与事件同事务持久化，没有relay、发送确认、消费者或MQ投递保证。

GET查订单时同时约束认证买家；重放使用当前锁定读读取订单与金额行，避免外层旧RR快照读到部分旧状态。当前仅创建和查看，不实现支付、自动关单、释放、订单列表或后台查看个人地址；后续接入生命周期必须扩展状态约束与可信仲裁流程。

## 页面重试

买家从商品页“前往下单”或/checkout进入，可填多个SKU、数量、可选已领取券和地址。发送前在当前标签页sessionStorage按买家ID保存待确认请求及随机UUID键；刷新/组件重建恢复同请求，同一账号的本地草稿可包含地址。成功或明确业务回滚后清理，网络/5xx/幂等冲突保持原键并锁表单，避免重复新意图。损坏的待确认草稿阻止发送而不是偷偷换key。切换账号清空可见表单，迟到旧账号响应不能显示给新账号；未确认草稿仍按原账号隔离直到成功/确定失败或标签页结束。

会话存储被用户清除、标签页关闭、不同设备/标签页或绕过UI新造key时，页面无法保证还是同一购物意图；后端幂等只对相同命名空间键有效。没有跨标签页购物车或全局购买去重。当前不支持支付，创建成功不等于扣款或发货。

## 复现

根目录`./mvnw.cmd -B -ntp -Pintegration '-Dit.test=OrderCreationIT' verify`，完整为`./mvnw.cmd -B -ntp -Pintegration verify`。web目录npm test、npm run build、npm audit --audit-level=high。使用真实MySQL/Redis，禁止在开发库运行测试CHECK故障注入。

浏览器关键实验在隔离Testcontainers应用与Vite代理完成：先普通下单一次，再让Playwright route.fetch实际提交第二单、收到201后route.abort丢弃响应；刷新页面移除拦截，点击重试，仍显示第二单。汇总应为2个独立意图、2单/2幂等映射/2条Outbox，库存共预占4件而不是6件。结果见[Day13报告](../progress/day-13.md)。
