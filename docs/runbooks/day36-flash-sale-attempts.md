# Day36 活动与持久受理记录

使用既有 Trade `database` profile，先显式运行 V22 迁移。沿用 Java21、锁定 MySQL 8.4 镜像、现有账号和 JWT。活动关联 Trade 本地商品 SKU，活动创建复用商品可售校验。受理时依据活动数据库时钟判断时间，时间窗口为开始时间包含、结束时间不包含。时间以 UTC Instant 输入，按微秒精度保存。

| 接口 | 身份与结果 |
|---|---|
| `POST /api/admin/flash-sales` | 管理员创建，201 返回活动 ID、SKU、活动价、数量、每用户上限、时间和 epoch。 |
| `GET /api/flash-sales/{id}` | 已登录用户读取。窗口状态为 UPCOMING、OPEN、ENDED。 |
| `POST /api/flash-sales/{id}/attempts` | 买家提交空请求体，202 返回受理号与 PENDING_ADMISSION。每次一件，活动当前上限为每用户一次。 |
| `GET /api/flash-sale-attempts/{uuid}` | 买家查询本人受理记录，其他买家返回 404。 |

创建体示意如下。SKU 来自已发布、启用的商品，金额为人民币分的字符串，数量为正整数。活动价格须容纳项目既有 1000 分固定运费，活动终止时间早于 2038-01-01。实际时间按需要填写。

```json
{
  "title": "本期活动",
  "skuId": "1",
  "salePriceCents": "1200",
  "totalQuantity": 20,
  "startsAt": "2027-01-01T02:00:00Z",
  "endsAt": "2027-01-01T03:00:00Z"
}
```

活动创建生成一次 epoch，受理记录复制该 epoch 与活动价。用户重复提交时，读取当前有效记录并返回原受理号。已有受理可以在活动结束后重读，新的买家请求按时间拒绝。epoch 已变化时返回 FLASH_SALE_EPOCH_CHANGED，原受理号仍可由本人查询，后续恢复流程需处理其资格。

MySQL 的 `purchase_attempt` 保存 UUID、活动、可信买家、epoch、数量、活动价快照和 PENDING_ADMISSION。受理状态持有数据库资格占位，生成列 active_buyer_id 形成活动加有效买家的唯一约束。并发插入通过唯一键归并到原行，READ COMMITTED 事务读取归并后的受理。生成列为后续明确释放资格保留约束结构，当前迁移只允许待入场且持有资格的状态。

每用户限制和活动总量分别建模。两个买家可以为限量一件的活动各保存待入场意图。活动数量在本日保持配置值，受理接口不会产生库存命令或订单。Day37 的 Lua 将按原 attemptId 做入场判定，Day38 再增加异步成单状态。受理号用于跟踪请求进度，客户端应继续按状态查询。

新请求在开始前返回 409 / FLASH_SALE_NOT_STARTED，结束后返回 409 / FLASH_SALE_ENDED。已有受理在同一 epoch 内重试仍返回原记录。非法数量、金额、时间和 JSON 数值类型返回 400，未登录返回 401，角色不符返回 403。启动读取 V22 表结构以尽早暴露迁移遗漏。

```powershell
. ./scripts/env.ps1
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=FlashSaleAttemptsIT,MySqlMigrationIT,OrderCreationIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
```

测试使用真实 MySQL。并发重复、数据库唯一约束、时间窗口、私有查询、插入回滚与 epoch 不匹配均从 HTTP 与数据库核对。Redis Lua、令牌返还、总量最终约束和成单恢复继续按每日计划逐项实施。
