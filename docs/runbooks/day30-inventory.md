# Day30 独立库存服务

独立 JAR 在 `127.0.0.1:8082` 提供预占、释放和已提交命令查询。它使用自己的 MySQL 库 `commerceflow_inventory`。现有 Trade 订单流仍使用 Day29 本地实现。下述操作用于隔离环境和迁移演练。

## 初始化和启动

在仓库根目录执行 PowerShell 7 命令。

```powershell
./scripts/init-inventory-env.ps1
docker compose --env-file deploy/versions.env --env-file deploy/inventory/.env -f deploy/inventory/compose.yml up -d --wait
./scripts/migrate-inventory.ps1
./scripts/migrate-inventory.ps1 -Action validate
./mvnw.cmd -B -ntp -pl backend/inventory-service -am package
```

初始化脚本只生成一次被 Git 忽略的本机配置。Docker 空卷初始化账号，Flyway 由迁移账号显式执行。准备实验数据时，用可信的库存导入工具单独导入 SKU 库存事实。空库可启动，未知 SKU 会被拒绝。应用从进程环境读取 `INVENTORY_DB_URL`、`INVENTORY_DB_PASSWORD`、`INVENTORY_COMMAND_TOKEN`，缺省用户名是 `inventory_app`。本机连接示例为 `jdbc:mysql://127.0.0.1:13308/commerceflow_inventory?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectTimeout=3000&socketTimeout=5000`。由本机配置工具注入环境后运行以下命令。

```powershell
java -jar backend/inventory-service/target/inventory-service-0.1.0-SNAPSHOT.jar
Invoke-RestMethod http://127.0.0.1:8082/actuator/health
```

## 远程命令

路径沿用 [Day29 契约](../architecture/day29-service-boundaries.md)。调用方使用 `Authorization: Bearer` 及库存命令令牌。缺少令牌时返回 401。有效载荷的业务拒绝返回 HTTP 200 和 `INVENTORY_REJECTED`，请求格式、路径订单号与命令冲突分别走 HTTP 400 或 409。查询命令时同样需要可信身份，路径订单号不匹配返回 404。令牌通过配置注入，应用默认仅监听回环。跨主机场景需要受保护的传输与后续的服务身份方案。

网络超时或服务错误后查询原命令，必要时使用原命令 ID 和语义一致的内容重试。相同命令返回持久化结果，重排 SKU 保留语义，变更同一命令的参数返回 409。业务拒绝也有持久结果。预占和释放事务同步提交库存行、预占行、流水和命令结果。当前约定回传操作版本供后续协调器使用，跨命令版本顺序和取消先到的墓碑仍待后续实现。命令结果走查询接口，事件发布和消费由后续计划接入。

## 数据迁移与切换

迁移演练使用实际 Trade V18 表结构，只读连接导出四张库存表，独立目标连接按库存、预占头、预占明细、库存流水的顺序导入。保留版本、请求摘要、逻辑买家和流水 ID，目标表仅使用本库外键。现有目录可售状态和订单调用方身份由 Trade 校验，库存以本库库存 SKU 为接收范围。生产操作前先冻结库存、目录相关写入和相关扫描，校验在途订单，再以单一写入方切换。生产批量导入工具、真实数据迁移与重放窗口待实测。

当前保留原订单路径，避免远端库存先提交、之后本地订单回滚而留下预占，或支付确认把远端读误当作事务锁。正式切换还需要协调器可查询并补偿未知结果，以及发货、退货、库存管理的接入。恢复时按原库和新库各自读连接对账，采用明确的单写入方。

```powershell
./mvnw.cmd -B -ntp -pl backend/inventory-service -am -Pintegration verify
```
