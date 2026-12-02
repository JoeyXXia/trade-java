# 第二周订单模型与不变量（Day14工程复盘）

基线为Day8–13实现、V5–V9迁移。前四周仍是trade-service模块化单体；以下不是已拆分的库存微服务，也不是支付闭环。核心源码：[订单协调](../../backend/trade-service/src/main/java/dev/commerceflow/trade/orders/OrderService.java)、[权威计价](../../backend/trade-service/src/main/java/dev/commerceflow/trade/pricing/PricingService.java)、[库存预占](../../backend/trade-service/src/main/java/dev/commerceflow/trade/inventory/InventoryReservations.java)。

## ER与关联性质

实线表示已存在的物理外键，箭头由引用表指向被引用表；虚线表示业务逻辑关联，不是数据库强制外键。省略created_by/updated_by等重复用户外键以保持可读性，完整定义以迁移为准。

```mermaid
flowchart TB
  user[app_user<br/>PK id]
  product[catalog_product<br/>PK id / version]
  sku[catalog_sku<br/>PK id / UQ sku_code]
  stock[inventory_stock<br/>PK sku_id / physical / reserved / version]
  hold[inventory_reservation<br/>PK order_id / buyer_id / request_hash / state]
  held[inventory_reservation_line<br/>PK order_id + sku_id / quantity / state]
  event[inventory_event<br/>PK id / UQ sku_id + stock_version]
  repair[catalog_cache_repair<br/>PK id / product_id]
  sku -->|product_id| product
  stock -->|sku_id| sku
  hold -->|buyer_id| user
  held -->|order_id| hold
  held -->|sku_id| stock
  event -->|sku_id| stock
  event -->|nullable order_id| hold
  repair -->|product_id| product
```

```mermaid
flowchart TB
  user[app_user]
  campaign[coupon_campaign<br/>PK id / supply / issued / expires_at]
  claim[coupon_claim<br/>PK id / UQ campaign_id + buyer_id<br/>UQ nullable reserved_order]
  order[trade_order<br/>PK id / buyer_id / receiver / address / state]
  price[price_snapshot<br/>PK order_id / buyer_id / coupon_claim_id<br/>subtotal / discount / shipping / payable]
  lines[price_snapshot_line<br/>PK order_id + sku_id<br/>name / unit_price / quantity / product_version]
  sku[catalog_sku]
  request[order_request<br/>PK buyer_id + operation + request_key<br/>UQ order_id / request_hash]
  outbox[trade_outbox<br/>PK event_id / UQ order_id + event_type]
  hold[inventory_reservation]
  claim -->|campaign_id| campaign
  claim -->|buyer_id| user
  order -->|buyer_id| user
  price -->|buyer_id| user
  price -->|nullable coupon_claim_id| claim
  lines -->|order_id| price
  lines -->|sku_id| sku
  request -->|order_id| order
  request -->|buyer_id| user
  outbox -->|order_id| order
  order -. same id, coordinator .-> price
  order -. same id, coordinator .-> hold
  claim -. reserved_order, unique logical binding .-> order
```

price_snapshot和inventory_reservation先于真实订单引入，仍可被内部实验独立使用；不能画成它们的order_id均强制引用trade_order。协调器负责真实订单的同买家、同SKU/数量、一次事件关联，Day14测试直接检查这些关系。没有通过补造历史订单或新增迁移伪装为物理FK。订单明细复用价格快照行，不维护第二份可漂移的金额。

## 金额与库存

| 事实 | 当前规则 | 验证与限制 |
|---|---|---|
| 币种/精度 | CNY分，long；HTTP ID/金额字符串 | 大于2^53仍精确；multiplyExact/addExact/subtractExact拒绝溢出 |
| 商品小计 | DB当前单价×数量逐行求和 | 数量1–999，1–50个不同SKU；缓存旧价不能决定交易金额 |
| 优惠 | 一单至多一张满减券，只对商品小计判断门槛 | 发行上限与用户唯一键；不是叠券/复杂策略引擎 |
| 运费/应付 | 固定1000分；payable=subtotal-discount+1000 | 4000-500+1000=4500；商品被抵完仍付运费 |
| 库存余额 | 0≤reserved≤physical；available=physical-reserved | physical是未发货实物；预占/释放只改变reserved |
| 库存流水 | 每SKU每版本唯一，初始化v0，动作成功版本+1 | 当前有INITIALIZE/ADJUST/RESERVE/RELEASE；失败不得留版本或流水 |
| 真订单关联 | 价格行与预占行双向SKU/数量一致 | 只余额对账不能发现“收两件的钱但只占一件”的错误 |
| Outbox | ORDER_CREATED/PENDING，金额与价格快照一致 | 落库不是MQ投递，尚无relay、消费者或ACK语义 |

价格/地址快照在本阶段没有更新入口，成功重放不重算价格。AVAILABLE→RESERVED是目前券预占路径；库存另有RESERVED→RELEASED内部能力。真实订单只PENDING_PAYMENT，支付核销/关单/发货/过期释放尚未接入，不把未来状态画成已实现。工程v0.2不等于支付可用版本。

## 一笔事务与MVCC

```mermaid
sequenceDiagram
  participant UI as 买家页面
  participant O as OrderService代理
  participant P as PricingService代理
  participant I as InventoryReservations代理
  participant DB as Trade MySQL
  UI->>O: 身份 + key + 商品/券/地址
  O->>DB: BEGIN，排他锁有效买家，查幂等映射
  alt 已成功的同内容请求
    O->>DB: 当前锁定读原订单/金额/明细
    O-->>UI: 200 原订单
  else 新意图
    O->>DB: 插入订单，取得生成ID
    O->>P: reserve (MANDATORY)
    P->>DB: 活动→券→全部商品父行→SKU；权威计价与券/金额快照
    O->>I: reserve (MANDATORY)
    I->>DB: 预占头→库存升序；条件SQL与流水
    O->>DB: 幂等映射 + Outbox
    alt 任意一步异常
      O->>DB: ROLLBACK 全部本地变更
      O-->>UI: 明确业务拒绝或依赖错误
    else 全部成功
      O->>DB: COMMIT
      O-->>UI: 201 新订单
    end
  end
```

@Transactional入口必须经注入代理；其他模块MANDATORY加入外层事务，不能把调用移到异步线程或通过自调用误以为开启新事务。先取得买家排他锁，不能先让库存拿共享用户锁再升级；同买家创建因此串行化，这是正确性取舍，未宣称吞吐优势。

普通RR一致性读可能看到早先快照，拿到锁不代表后来普通SELECT就自动变成新快照。目录可售与成功幂等重放使用当前锁定读；Day12另有旧RR快照后重试实验。固定锁序降低冲突风险，不保证未来任意混合事务绝不死锁。AUTO_INCREMENT失败留空洞正常，不能用ID连续判断订单是否丢失。

幂等命名空间为(认证用户,CREATE_ORDER,key)，摘要是规范商品顺序、券与strip后的地址/收件人JSON。成功键同内容重放，改内容冲突；失败全回滚，不保留失败绑定。未知响应必须原键原内容重试，不能拿一次404或网络错误当作“后端肯定没提交”。Day13真实浏览器已经演示收到后端201后丢弃响应，刷新后仍返回原单；本日HTTP/DB重复演示，不冒充本日再次跑浏览器。

## 当前工程状态与后续

Day8商品、Day9预占、Day10梯度、Day11缓存、Day12计价、Day13创建和本日复盘构成第二周工程基线。Day10本机500请求有池超时，Day11只承诺有界陈旧，npm审计中危仍须如实保留。支付、关单仲裁、消息可靠性和拆服务仍在未来计划。

个人闭卷复现请独立解释：为何第一SKU写成功也可能最终为0；为何只看余额不够；为何成功重试不能重新按现价收费；为何Outbox存在不等于消息已送达。该学习清单与工程基线标签分开记录，不代替学习者完成。
