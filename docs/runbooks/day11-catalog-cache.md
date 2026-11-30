# Day11：商品详情缓存

仅买家商品详情走Cache Aside，列表/管理员详情/报价/库存可售校验继续访问MySQL。Redis是可丢弃读模型，不是价格或库存事实源。未实现缓存订单、通用二级缓存或跨服务消息。

## 启用

先停止旧JAR并构建，按既有显式迁移脚本应用V7；迁移不随启动执行。用自己的开发环境变量启用`database,catalog-cache`两个profile：

```powershell
$env:SPRING_PROFILES_ACTIVE='database,catalog-cache'
$env:COMMERCEFLOW_CACHE_HOST='127.0.0.1'
$env:COMMERCEFLOW_CACHE_PORT='16379'
# COMMERCEFLOW_CACHE_PASSWORD通过本地秘密配置注入，不打印或提交。
# TRADE_DB_URL/TRADE_DB_USER/TRADE_DB_PASSWORD/JWT_SECRET_BASE64沿用身份手册。
```

只启用database仍直接读DB，不创建Redis客户端或补偿任务；默认健康启动不连接数据库/Redis。所有同项目实例应使用一致profile、Redis实例和时钟。启用缓存会验证catalog_cache_repair表存在，缺迁移或缺必需配置会拒绝启动。Redis宕机/口令错误不会把详情假装成不存在，而是回源；不要在公网暴露Redis。

复用已锁定Lettuce版本，仅将既有test依赖提升为生产依赖，没有新框架。Redis连接懒建立，连接与命令超时250ms，断连拒绝排队、请求队列上限128；一个详情未命中可能多次访问Redis，不能将250ms理解为整个HTTP上限。每进程64个固定锁条带合并同条带内的回源，锁不跨实例；不同ID可能共享条带排队。没有分布式限流或全局击穿保证。

## 失效与补偿

目录create/edit/addSku/editSku与V7任务INSERT同事务；失败一起回滚。afterCommit只尝试Redis失效，不删除SQL任务；成功也由后续补偿统一清理，避免使用已提交但仍绑定的事务资源假装提交任务删除。5秒一次扫描最早50项，成功失效才按唯一任务ID删除，失败留待下轮，不清库。可配置commerceflow.cache.repair-delay-ms，不能把扫描间隔当成积压状态下的恢复上界。多实例重复执行只多做一次安全失效。

key为`cf:catalog:v1:{productId}:data`与`:generation`，共用Redis Cluster hash tag。失效Lua原子更换60秒代次并删除data。MISS在DB读取前取得代次和Redis TIME；回填Lua仅在代次仍相同且原截止时间未过时写入，TTL取截止时间减Redis当前时间。迟到旧读在失效之后不能回填旧代次；代次自然过期也拒绝旧加载者。删除成功、SQL清理前崩溃可安全重放。

正值缓存30–40秒随机TTL，404空值3秒；缓存JSON错误回源重建。TTL从DB加载前计时，加载耗时消耗TTL，不在晚回填时重新开始。使用Redis TIME而非应用节点时钟计算截止；Redis时钟跳变、非预期外部写入、未来绕过此协议的缓存生产者不在保证内。

这仍是有界陈旧：已经拿到的旧响应可能在提交后返回；Redis失效失败时旧详情可能持续到原截止，正值至多40秒、负值至多3秒（从加载前的Redis时间起，非端到端响应时间）。补偿成功通常更早收敛，但不承诺固定5秒恢复。报价和未来结算重新读MySQL，缓存旧价不能决定交易金额。迟到旧读实验允许该在途请求返回旧值，但断言Redis未被重新污染。

长期Redis不可用时走数据库，任务可能积压；当前无容量告警面板、重试退避或全局数据库回源限流。不要以本日功能宣称已解决任意规模击穿、穿透和雪崩。固定条带、短空值TTL和随机正值TTL只是当前最小控制。

## 复现

根目录`./mvnw.cmd -B -ntp -Pintegration '-Dit.test=CatalogCacheIT' verify`；完整`./mvnw.cmd -B -ntp -Pintegration verify`。用隔离MySQL/鉴权Redis，测试主动CLIENT PAUSE后恢复，禁止在开发/生产Redis运行该故障命令。没有FLUSHDB/FLUSHALL。测试的1小时补偿间隔仅避免调度竞争，通过显式repair调用复现恢复；生产默认5秒。

结果、失败和提交见[Day11报告](../progress/day-11.md)。学习资料：[Redis EXPIRE](https://redis.io/docs/latest/commands/expire/)、[Redis EVAL](https://redis.io/docs/latest/commands/eval/)、[Spring6.2事务阶段](https://docs.spring.io/spring-framework/reference/6.2/data-access/transaction/event.html)。
