# Day32 同机发现与库存调用

Day32 新增可选 `inventory-discovery` profile。默认本地库存和 Day31 回环直连配置沿用原入口。Trade V20 必须显式迁移；迁移为历史命令生成追踪 ID，无法恢复迁移前的入口追踪。

## 启动条件

启动已经锁定镜像的单机 Nacos。Compose 将 HTTP 8848 和客户端 gRPC 9848 绑定回环接口。注册表是同机实验配置，认证处于关闭状态，部署环境必须隔离于不受信本地进程；它没有启用跨主机传输。

```powershell
$env:NACOS_AUTH_TOKEN = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(48))
$env:NACOS_AUTH_IDENTITY_KEY = 'commerceflow-local'
$env:NACOS_AUTH_IDENTITY_VALUE = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
docker compose --env-file deploy/versions.env -f deploy/discovery/compose.yml up -d
```

按 Day31 的步骤配置三库，向 Trade 与 Inventory 进程注入同一个由 64 个随机十六进制字符组成的 `INVENTORY_COMMAND_TOKEN`。示例变量值 `NACOS_SERVER_ADDR=127.0.0.1:8848`、`NACOS_GROUP=COMMERCEFLOW`，可设置独立 `NACOS_NAMESPACE`。应用上下游应使用相同组和命名空间，令牌来自本机密钥配置，无默认值。使用同一库存库准备两个不同端口的库存进程，各自启用 `inventory-discovery`。Trade 使用 `database,payments,inventory-saga,inventory-discovery` 与 Day31 的库存远程模式开关。该 profile 使用服务名 `inventory-service`；库存注册回环地址，客户端在派发前拒绝其他地址。Nacos 3.0.3 的容器启动脚本即使在同机无认证模式也要求初始化变量。

## 超时、身份和恢复

Feign 的库存连接超时为 1 秒、读取超时为 2 秒，关闭跟随重定向、应用级自动重试与 LoadBalancer 额外缓存。Nacos 客户端仍异步接收或查询实例列表，停机发现可能需要传播时间。连接和 socket 读取设置按单次调用生效，旧命令的查询和重发属于两个调用，各有预算。注册传播、响应总读体、整体业务收敛和多实例容量尚待专项验证。

Inventory 入口单独校验服务令牌。浏览器 JWT 和调用方声称的用户、角色、追踪头不能赋予内部权限。Trade 生成入口 trace，随命令 Outbox 保存，在查询及重发时沿用。Inventory 在认证后接受规范 UUID，首次持久结果保存该 trace；旧直连调用没有追踪头时由服务端生成。实例替换使用同一个库存库，Trade 先按原命令 ID 读回持久结果，未找到时才重发同语义命令。租约保护确认权，发出的请求仍可能继续在远端执行。

```powershell
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=InventoryDiscoveryIT,InventoryServiceIT,InventoryReservationSagaIT' '-Dfailsafe.failIfNoSpecifiedTests=false' verify
```

[OpenFeign 4.3.3 参考](https://docs.spring.io/spring-cloud-openfeign/reference/4.3/spring-cloud-openfeign.html) · [Nacos 3.x 健康检查](https://www.nacos.io/en/docs/next/manual/admin/monitor/)
