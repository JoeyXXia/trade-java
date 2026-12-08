# Day19 模拟履约

按既有显式迁移运行至Trade V13，沿用database,payments和独立provider配置。应用不自动迁移/seed。履约接口位于Trade单体，不新增服务。

ADMIN/OPERATOR：POST `/api/operations/orders/{id}/pick` 拣货，POST `/api/operations/orders/{id}/ship` 出库发货。正文 `{"eventId":"调用方生成的小写UUID"}`。发货前须已支付并拣货，且没有退款申请。物流号由服务器生成CF_SIM_ID，仅为模拟标识。

BUYER：GET `/api/orders/{id}/fulfillment` 查自己的状态与物流号；POST `/api/orders/{id}/received` 同样传eventId确认签收。其他买家404，买家不能调运营动作。重复同事件/同阶段返回当前结果，不重复出库或签收；同eventId跨订单/阶段冲突409。无自动签收或外部匿名物流回调。

状态与付款分离。出库事务同时减少physical/reserved、记录SHIP审计、更新履约、写ORDER_SHIPPED Outbox；签收写DELIVERED与ORDER_DELIVERED。Outbox仍仅本地存储，没有MQ relay。事件消费者不可假设已有生产可靠投递。

退款先受理，发货409；发货先完成，退款记录return_state=PENDING，确认退款只完成退款事实，不增加库存或将SHIPPED改为RELEASED。后续必须走Day20退货验收，不能手工加库存或复用发货前release。退款与发货竞争用同一买家/订单锁，不靠页面按钮裁决。

真实验收见FulfillmentIT：两SKU扣减、重复物流事件、买家/运营权限、退款竞争、发货末尾写失败回滚。根目录 `./mvnw.cmd -B -ntp -Pintegration verify`；定向测试前先根目录打包provider JAR。故障只注入隔离测试库，不操作开发数据。
