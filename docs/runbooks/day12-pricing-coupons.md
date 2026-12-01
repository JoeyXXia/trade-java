# Day12：权威计价与优惠券

复用trade-service/JDBC/MySQL。先停止旧JAR，构建并按既有显式迁移流程应用V8；不自动迁移、seed或发券。database profile启动检查四张新增表；默认健康profile不连DB。今天只实现AVAILABLE→RESERVED，USED、关单释放/过期释放及退款不退券规则留给支付/关单日接入，不声称完整生命周期完成。

## API

| 方法与路径 | 权限及请求 |
|---|---|
| POST /api/admin/coupons | ADMIN；title、thresholdCents/discountCents字符串、supply整数、expiresAt UTC Instant；201返回id字符串 |
| POST /api/coupons/{campaignId}/claim | BUYER；无业务请求体，返回领取id/campaignId/state；同活动每用户一张，重复返回原记录 |
| POST /api/pricing/preview | BUYER；items:[{skuId字符串,quantity整数}]，可选couponClaimId字符串；仅预览，不占库存/券，不写快照 |

创建示例：`{"title":"满30减5","thresholdCents":"3000","discountCents":"500","supply":100,"expiresAt":"2027-01-01T00:00:00Z"}`。必须替换为自己计划的未来时间；当前TIMESTAMP业务范围限制在未来至2038-01-01，已过期活动不能新领或预占。没有活动修改/删除入口，金额规则一旦创建保持不变。

价格请求：`{"items":[{"skuId":"1","quantity":2},{"skuId":"2","quantity":1}],"couponClaimId":"3"}`。未知JSON字段拒绝，包括客户端总价、运费、buyerId、orderId。金额与ID为规范正long字符串，拒绝JSON数字、指数、小数、前导零和溢出；quantity只接受整数1–999，每次1–50个不同SKU。活动supply为整数1–1000000，门槛与优惠均正数且优惠不大于门槛。

服务器单价来自MySQL CatalogAvailability的当前锁定读，不读Redis展示缓存；先按SKU规范排序，所有父商品升序锁定，再逐SKU校验。商品小计使用multiplyExact/addExact；固定运费1000分（10元），满减只基于商品小计，不含运费：payable=subtotal-discount+1000。没有阶梯运费、叠券或满额免运费。满减刚好抵完商品小计时仍付运费，任何long加法/乘法溢出均拒绝。1000分×2+2000分=4000，满3000减500，再加运费1000，应付4500分。

## 券与快照事务

领取先锁有效用户，再活动行FOR UPDATE；同活动每用户唯一键、issued条件增量与领取行同事务。库存或发行上限不靠Java计数。已有领取重试即使已预占/过期也返回原领取状态，不再增加issued；是否还能使用由预览/预占检查活动到期时间与状态决定。

PricingService.reserve(可信orderId,buyerId,Request)只供未来订单协调层调用，MANDATORY要求外层事务，无公网预占入口。orderId为正long逻辑键，尚无真实订单表，不是客户端幂等key。预占方法先排他锁用户，避免共享锁升级死锁；活动→领取行→全部商品父行升序→SKU升序，活动/归属不可变的ID预查询不作为最终状态裁决。用户粒度排他锁会序列化同买家的所有计价预占，是当前明确取舍，未做吞吐优化。

claim的reserved_order唯一，快照头order_id主键且只有一个coupon_claim_id，保证一单至多一券；领取状态条件更新防止同券分配两单。券状态、金额快照头/行与未来订单操作同本地事务。任一SKU不可售、门槛不够、快照失败或外层失败，全部回滚。快照记录SKU名、单价、数量、商品版本、小计、优惠、运费、应付与CNY。没有快照更新/删除接口。

重试摘要含buyer、规范SKU/数量与券ID；同order同内容返回原快照，改内容/买家冲突。重试读取头/行使用当前锁定读，避免旧RR快照漏读新提交内容。失败整体回滚，不保存失败结果，完整HTTP幂等语义和订单/库存/Outbox联动留Day13。跨买家错误复用同orderId不能认为是有效幂等请求；数据库唯一键拒绝冲突，未添加自动死锁重试。

新建协调事务应避免先建立旧RR一致性快照再使用后来才提交的活动/领取ID，父ID预查询可能看不到新资源并拒绝；不因旧快照伪造可用券。价格预览不锁定将来价格、不承诺库存充足；订单创建时必须再次在自己的事务调用权威计价与库存预占。

Day13接入时必须先取得买家排他锁/调用计价，再调用库存预占，不能先让库存取得共享用户锁后在计价升级锁。活动领取应在创建协调事务之前完成；完整订单入口必须统一该锁序，不能任意排列内部API。

## 验证

根目录`./mvnw.cmd -B -ntp -Pintegration '-Dit.test=PricingIT' verify`或完整`./mvnw.cmd -B -ntp -Pintegration verify`，需要真实Linux Docker。测试有隔离MySQL、真实注册登录/HTTP、并发起跑屏障、外层异常及CHECK故障注入；不在开发库注入故障。每例对账issued=领取记录数、已预占券有对应快照、快照小计=明细金额之和。进度与实测见[Day12报告](../progress/day-12.md)。
