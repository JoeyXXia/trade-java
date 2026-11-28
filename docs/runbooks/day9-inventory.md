# Day 9：库存预占模型与调整API

本日是trade-service内部库存模块，复用真实MySQL、JDBC和本地事务。先停止旧JAR、构建，再显式执行scripts/migrate-day2.ps1应用V6；database profile启动会检查库存四张表。没有自动迁移、演示种子或库存默认值，新增SKU需管理员明确初始化。

## 已实现与边界

physical为未发货实物，reserved为当前预占，available=physical-reserved，始终0≤reserved≤physical。库存调整修改physical的绝对值，不修改reserved；低于reserved拒绝。预占增加reserved，释放减少reserved，physical都不变。本日只实现RESERVED/RELEASED，支付确认、发货、退货、跨服务命令和释放墓碑在后续Day接入。

没有买家预占/释放HTTP接口。InventoryReservations是可信订单协调层的内部API，orderId和buyerId必须由后续真实订单上下文提供，不能直接转发客户端自报值。目前order_id是正long逻辑键，无生产订单表/FK，测试中的订单工作表只是事务夹具。Day8报价仍只检查目录与价格，不证明有库存或已预占。

## 管理API（仅ADMIN）

| 方法/路径 | 请求与行为 |
|---|---|
| POST /api/admin/inventory/skus/{id} | 初始化；physical为非负long字符串，reason为非空字符串，201 |
| GET /api/admin/inventory/skus/{id} | skuId、physical、reserved、available、version均为字符串 |
| PUT /api/admin/inventory/skus/{id} | physical、version字符串与reason；改为目标physical，成功版本+1 |
| GET /api/admin/inventory/skus/{id}/events?limit=20 | 最新流水，按stockVersion降序；limit=1–100 |

请求示例（应替换为自己明确创建的本地SKU）：

```json
{"physical":"10","reason":"首次盘点十件"}
```

```json
{"physical":"12","version":"0","reason":"收货复核后补录两件"}
```

计数与版本范围0–9223372036854775807，规范十进制字符串；拒绝数字JSON、小数、指数、前导零、负号和溢出。reason上限255字符，拒绝缺失/空白/数字JSON；客户端不能传actorUserId等额外字段。实际actor来自JWT认证上下文，traceId来自服务器过滤器。重复初始化409，旧版本409，低于预占量409，资源不存在404；非ADMIN403，匿名401。

库存行及流水同事务，审计插入失败不能留下新余额。流水记录before/after的physical、reserved，stockVersion、原因、可信actor或系统NULL、traceId与时间。每SKU每版本唯一，初始化是版本0，后续每次有效动作版本+1；失败不增加版本或流水。不提供无原因覆盖库存、删流水或清库入口。

## 内部预占调用约定

```text
在外层本地事务中：
  reservations.reserve(可信orderId, 可信buyerId, List<Line(skuId,quantity)>);
  写入未来订单/其他本地业务；成功一起提交，失败一起回滚。

确认业务允许释放后，在外层事务中：
  reservations.release(可信orderId, "已确认取消的原因");
```

两个方法都为MANDATORY，必须通过注入Bean代理调用，无外层事务直接失败。不捕获后强行提交rollback-only事务，也不将同一事务资源拆到异步线程。当前没有自动重试未知结果。

只有已提交的预占头才约束已完成请求的重试；失败整体回滚时不保留预占结果。业务幂等键与失败结果的持久化由后续订单实现负责。未知orderId释放报不存在，不创建释放墓碑；服务拆分后的迟到命令防护尚未实现。

每次1–50个不同SKU、每SKU数量1–999，重复SKU拒绝。先按SKU排序形成规范摘要，摘要含buyerId、SKU和数量，输入顺序不影响幂等判定；同orderId不同内容或buyer拒绝。同内容已预占返回既有结果；已释放后同请求返回RELEASED，不重新占库。新订单逻辑键才能重新申请，不复用已终结orderId。

并发同orderId使用INSERT ... ON DUPLICATE KEY UPDATE取得头行并SELECT FOR UPDATE，creation_token仅用于区分本次插入和重试，避免依赖驱动affected-rows模式；不会覆盖原buyer/hash/状态。header、唯一(order_id,sku_id)明细、库存和流水同事务。缺库存、任一SKU不足、下架/禁用、审计失败会回滚全部。

## 锁顺序与条件更新

预占：有效buyer共享锁→预占头行→所有product ID升序→所有catalog SKU ID升序→所有库存SKU ID升序。先取得全部父商品锁，再逐SKU调用已有目录guard，避免SKU排序与父商品排序交错。释放：头行→明细SKU顺序→库存SKU顺序，不回头请求目录锁。管理调整只锁目标库存行。

```sql
UPDATE inventory_stock
SET reserved=reserved+?, version=version+1
WHERE sku_id=? AND physical-reserved>=? AND version<?;
```

预占检查影响行数为1；余额CHECK是最后防线。释放使用reserved>=quantity的条件减法。版本达到Long.MAX_VALUE明确拒绝，避免加一溢出。固定锁序降低应用内死锁风险，不宣称所有未来混合事务或数据库外写入都不会死锁。

release仅适用于已存在的预占；不存在时拒绝，当前没有“先取消再迟到预占”的跨服务墓碑保证。释放本身不验证支付/关单，可信订单协调层必须先确认业务仲裁结果；未接入前不开放给公网。支付、库存和订单完整一致性不能由本日库存模型代替。

## 验证与学习

根目录执行`./mvnw.cmd -B -ntp -Pintegration verify`；定向为`./mvnw.cmd -B -ntp -Pintegration '-Dit.test=InventoryReservationsIT' verify`。真实MySQL小规模两请求竞争，验证最后一件、逆序多SKU、同订单重试和并发释放；100/200/500并发梯度与性能测量留Day10。

每个库存IT结束核对reserved=有效预占明细数量之和、头/行状态一致、最后流水余额匹配库存、流水数量=version+1。测试中的故障SQL只作用于自己的Testcontainers schema；不在开发库注入CHECK或重置余额。结果见[Day9报告](../progress/day-09.md)。

学习：[MySQL8.4不同语句的锁](https://dev.mysql.com/doc/refman/8.4/en/innodb-locks-set.html)、[Spring6.2事务传播](https://docs.spring.io/spring-framework/reference/6.2/data-access/transaction/declarative/tx-propagation.html)。亲自解释条件更新、悲观锁与版本防覆盖的不同职责；用失败后数据库后置断言说明为什么“第一行写入成功”不代表整个事务已提交。
