# Day 9：库存预占模型

日期：2026-11-28（上海）。用户手动要求“推进一天”，本轮从Day8推进到Day9。开工main与origin/main一致，为181cae98f87ea0ed049dd6f5a171ed821fa0115d。项目两个定时任务继续暂停，时间设置不变；没有操作其他项目。原有.gitignore、docs/handbook/和scripts/build_handbook.py修改保留，不纳入今日提交。

## 当前实现与最小方案

Day8已有商品/SKU、可信身份、JDBC事务与可售锁定校验，但没有库存、真实订单或支付账本。今天复用trade-service模块化单体、MySQL、JdbcTemplate和Security，不新增服务、框架或依赖；不实现库存页面或Day10的100–500并发实验。

三个可独立审查的改动：

1. V6创建库存余额、预占头/明细、版本流水；inventory包实现管理API、同事务预占/释放、固定锁序和幂等；ApiErrors补充库存400/404/409响应。
2. InventoryReservationsIT使用真实MySQL、真实随机端口HTTP及外层事务，覆盖竞争、回滚、故障注入和每例后的跨表对账。
3. 本报告、验证原始日志、库存运行手册、README与计划入口。保留旧报告与PDF版本。

涉及生产文件：backend/trade-service/src/main/resources/db/migration/V6__inventory_reservations.sql、同模块java/dev/commerceflow/trade/inventory/下五个类及identity/ApiErrors.java；测试为src/test/java/dev/commerceflow/trade/infrastructure/InventoryReservationsIT.java。无POM、前端或CI配置变更。

## 五项可观察验收条件

1. 余额始终满足0≤reserved≤physical，available=physical-reserved。两订单争抢最后一件恰好一个成功，另一个INSUFFICIENT_STOCK，数据库只留一份有效预占及对应流水。
2. 多SKU第二项不足，第一项余额、版本、明细、流水全部回滚；外层模拟订单工作表写入也一起回滚。没有外层事务时，预占和释放因MANDATORY直接拒绝。
3. 同orderId同buyer/规范明细重试不重复占库，输入顺序不影响摘要；改buyer/数量拒绝。并发释放只减一次，释放后同请求返回RELEASED而不重新占库，physical保持不变。
4. 库存初始化/调整仅ADMIN；原因必填，计数与版本为规范long字符串，拒绝数字JSON、前导零、指数、负值和溢出。旧版本/重复初始化409，physical不能低于reserved，流水带服务端actor与traceId。
5. 审计写入失败时余额也回滚。每个库存用例结束核对reserved=有效预占明细数量之和、头行状态一致、最后流水余额与版本匹配库存、流水数量=version+1。两请求SKU顺序映射到相反父商品顺序时仍都可完成。

## 实际验证

Docker Linux引擎已就绪，未跳过容器验收，未使用H2或mock代替数据库。V1–V6在隔离Testcontainers MySQL中显式执行，database profile真实启动；管理接口通过TestRestTemplate访问实际HTTP端口。本轮没有对开发库执行V6或写入开发数据；本地升级步骤见[运行手册](../runbooks/day9-inventory.md)。

- 初次定向：`./mvnw.cmd -B -ntp -Pintegration '-Dit.test=InventoryReservationsIT' verify`，10个库存IT及5个普通后端测试通过，见[inventory-initial.txt](../reports/day9/inventory-initial.txt)。
- 完整回归后补充跨父商品锁序场景，再执行`./mvnw.cmd -B -ntp -Pintegration verify`，2026-11-28 20:48:31（上海）BUILD SUCCESS：43个IT（库存11、授权5、目录7、迁移6、Redis1、令牌8、凭据5）及5个普通后端测试，0失败/错误/跳过，见[backend-verified.txt](../reports/day9/backend-verified.txt)。此前10个库存IT版本的完整成功日志[backend-final.txt](../reports/day9/backend-final.txt)保留。
- web目录`npm test`：6文件18项通过，见[frontend-tests.txt](../reports/day9/frontend-tests.txt)；`npm run build`类型检查与生产构建通过，见[frontend-build.txt](../reports/day9/frontend-build.txt)。前后端合计66项，其中新增11项库存IT，不把全部回归算成新增。前端本日没有变更。
- [当次npm审计](../reports/day9/npm-audit.json)：4项中危，0高危/严重；不宣称零漏洞。Boot/Flyway支持状态及Mockito动态代理警告沿用已知状态，原始日志保留，未借本日升级无关依赖。

本轮定向与完整回归均未发现真实失败。CHECK故障注入是测试主动制造的失败：调整写流水失败返回503，余额不变；多SKU释放在第二项流水失败时，第一项也恢复，头/行仍RESERVED。故障仅作用于测试自己的schema，清除后释放成功。没有把故障注入写成生产事故，也没有填写吞吐量、P95或未执行的压力测试结果。

## 最可能失败的边界与取舍

所有父商品先按ID锁定，再锁SKU和库存，避免“SKU升序但父商品逆序”造成交叉锁序。多SKU、并发同订单、逆序明细、跨父商品、释放重试及版本Long.MAX_VALUE均有验证；固定顺序降低风险，不保证未来任意混合事务绝不死锁，也没有添加无界重试。

幂等只约束已提交预占头。失败整体回滚后没有持久化失败结果，后续订单模块仍需业务幂等键。未知orderId释放报不存在，没有创建取消墓碑；跨服务迟到预占防护尚未实现。

今天只实现RESERVED/RELEASED，不宣称COMMITTED/SHIPPED已完成。order_id是可信协调层提供的正long逻辑键，没有伪造生产订单表或开放买家预占/释放入口。支付、关单仲裁、发货扣实物及服务拆分后续实现；Day8报价仍不保证库存。每次1–50个不同SKU、每项1–999件，拒绝重复SKU。

流水与余额同事务，管理员调整必须有原因且使用期望版本防覆盖。预占使用条件SQL及影响行数裁决，数据库CHECK兜底；版本耗尽拒绝继续加一。库存数量以字符串往返避免前端数字精度丢失。

Day10未开始。第一周本人独立讲解/复现及v0.1标记仍待完成，本轮没有替用户勾选或创建标签。

## GitHub交付

实现[8765f50](https://github.com/JoeyXXia/trade-java/commit/8765f50)、测试[8a25ff7](https://github.com/JoeyXXia/trade-java/commit/8a25ff7)、报告[5ed61a8](https://github.com/JoeyXXia/trade-java/commit/5ed61a8)已正常推送main，无强推。

[Actions 46146620874](https://github.com/JoeyXXia/trade-java/actions/runs/46146620874)绑定5ed61a809913fab8a48df0b3906cbf6444e69b0f，2026-11-28 20:54:26（上海）integration完成success；checks及两轮真实容器测试步骤均success。实际查询证据见[github-actions.json](../reports/day9/github-actions.json)。随后仅补录本节与CI证据，业务实现和测试与已验证SHA一致，不把补录提交本身宣称为已完成CI。
