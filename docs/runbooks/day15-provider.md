# Day15：独立支付模拟提供方

payment-simulator是独立JAR，默认端口8081且只绑定127.0.0.1。默认profile仍仅健康检查、不连数据库；业务API须显式启用provider profile。没有Trade表JOIN、共享Repository、Trade数据库账号、自动seed、真实支付渠道或Trade回调。

## 本地显式准备

```powershell
./scripts/init-provider-env.ps1
docker compose --env-file deploy/versions.env --env-file deploy/provider/.env -f deploy/provider/compose.yml up -d --wait --wait-timeout 180
./scripts/migrate-provider.ps1
```

新文件deploy/provider/.env由目录自己的.gitignore忽略，已存在拒绝覆盖；含独立root/migrator/app口令及随机64字节签名密钥，不打印或提交。新Compose只启动provider-mysql，复用锁定MySQL镜像，自己的卷与13307端口，不操作Trade Compose。初始化脚本仅在全新数据目录创建commerceflow_provider的账号/权限，不清已有卷；修改env不会自动旋转数据库旧口令。

provider_migrator仅本schema的SELECT/INSERT/UPDATE/DELETE/CREATE/ALTER/INDEX/REFERENCES，provider_app仅SELECT/INSERT/UPDATE/DELETE。迁移目录是payment-simulator/src/main/resources/db/provider，与Trade db/migration独立；V1只创建意图、收款和请求nonce表。脚本只支持migrate/validate/info，不自动repair/clean。默认应用不会运行迁移。

启动前在自己的终端安全读取env，只设置当前进程变量，不输出值：

```powershell
. ./scripts/env.ps1
$providerConfig=@{}
Get-Content deploy/provider/.env | ForEach-Object {
  if($_ -match '^([A-Z][A-Z0-9_]*)=(.*)$'){$providerConfig[$Matches[1]]=$Matches[2]}
}
$env:PROVIDER_DB_URL="jdbc:mysql://127.0.0.1:$($providerConfig['PROVIDER_MYSQL_PORT'])/commerceflow_provider?sslMode=DISABLED&allowPublicKeyRetrieval=true"
$env:PROVIDER_DB_USER='provider_app'
$env:PROVIDER_DB_PASSWORD=$providerConfig['PROVIDER_APP_PASSWORD']
$env:PROVIDER_SIGNING_KEY_BASE64=$providerConfig['PROVIDER_SIGNING_KEY_BASE64']
java -jar backend/payment-simulator/target/payment-simulator-0.1.0-SNAPSHOT.jar --spring.profiles.active=provider
```

真实引擎验收使用隔离Testcontainers，不要求为了测试启动开发Compose。当前仅验证Windows启动/工具和CI Linux Java路径，不把语法检查冒充所有平台手工验收。

## 命令协议

| HTTP | 行为 |
|---|---|
| PUT /api/provider/intents/{fixedId} | orderId/amountCents为正long字符串、currency为CNY；首次201，匹配重试200，异内容409 |
| GET /api/provider/intents/{fixedId} | 当前锁定读；未知404，返回OPEN/PAID/CLOSED及可选签名凭据 |
| POST /api/provider/intents/{fixedId}/pay | 仅模拟收款；OPEN→PAID，同本地事务存一份收款和不可变事件；重复返回原凭据，CLOSED拒绝409 |
| POST /api/provider/intents/{fixedId}/close | OPEN→CLOSED，PAID仍返回PAID；未知ID插入永久关闭墓碑，重复关闭幂等 |

fixedId为1–64位字母数字/下划线/连字符且首位字母数字。Trade接入时必须按订单生成稳定ID，任何超时重试都用原ID；provider对已绑定order_id另有唯一约束，不能另换意图ID重复收费。提供方把orderId当逻辑外部键，没有访问Trade以校验金额；可信调用方应从自己的订单快照提供金额。所有JSON数字金额、非CNY、额外字段或long溢出400。

关闭先到时还不知道金额，墓碑orderId/amount/currency均NULL，只能CLOSED。后来的创建即使参数合法也返回同一CLOSED，不补充元数据、不恢复OPEN，pay永远拒绝；这些NULL不是零元支付。墓碑没有TTL删除。此保证针对同一固定ID，不允许调用方换ID逃避关闭。

模拟pay不是对Trade下单进行支付，不核销券、不改变订单、不释放库存，也不发送回调。退款、回调注入/投递与Trade验签/仲裁是后续任务。关闭与pay锁同一意图行，条件状态转换和唯一收款表保证已付或已关一个终态；收款行失败时PAID更新也回滚。

## HMAC与重试

业务路径每次请求都须有X-Provider-Timestamp（epoch秒）、X-Provider-Nonce（小写UUID）、X-Provider-Signature（64位小写hex）。GET/无体命令签空字节；PUT签实际发送的UTF-8字节，空白变化也改变摘要。禁止query string，单体限16KiB。

```text
request-v1\nMETHOD\n/path\nepochSeconds\nnonce\nsha256Hex(rawBody)
signature = hex(HMAC-SHA256(secretBytes, canonicalUtf8))
```

时间允许本机±60秒，比较使用MessageDigest.isEqual；密钥Base64解码至少32字节，缺失/弱密钥启动失败，没有仓库默认值。nonce在提供方表中唯一，验证后独立提交；相同签名头重发401，即使原业务已失败。每次HTTP重试生成新时间/nonce/签名，但业务fixedId和订单金额保持原值。过窗口nonce按应用epoch小批清理；要求受控时钟，不是生产级密钥轮换、mTLS或多商户协议。

收款事件原JSON字符串保存在TEXT并校验JSON_VALID，避免MySQL JSON重排导致签名改变。receipt返回payload字符串和签名：hex(HMAC-SHA256(secretBytes,"event-v1\n"+payloadUtf8))，与请求域隔离。事件含eventId/schemaVersion/eventType/intentId/paymentId/orderId/amountCents/currency/paidAt；同一收款跨进程查询仍为同一payload与签名，不重新生成事件ID。

调用工具只访问本机，使用自己的忽略env文件，不显示共享密钥：

```powershell
./scripts/provider-request.ps1 -Method PUT -Path /api/provider/intents/pay_order_1 -Body '{"orderId":"1","amountCents":"4500","currency":"CNY"}'
./scripts/provider-request.ps1 -Method POST -Path /api/provider/intents/pay_order_1/pay
./scripts/provider-request.ps1 -Path /api/provider/intents/pay_order_1
```

工具支持Port、EnvFile和AsJson，便于隔离测试；不手工复用签名头。错误签名/重放401，未知404，状态/内容冲突409，DB不可用503。超时/503意味着调用结果未知，调用方不得据此释放Trade库存或券。

## 复验

根目录`./mvnw.cmd -B -ntp -pl backend/payment-simulator -Pintegration verify`；完整`./mvnw.cmd -B -ntp -Pintegration verify`。测试实际执行部署账号脚本、用migrator显式迁移、runtime app访问、错误签名/重放、关闭墓碑、pay/close竞争及账本故障；另外启动打包JAR子进程查询原凭据，Windows再用独立PowerShell签名实现调用它。子进程及临时密钥文件有finally清理，不使用开发账号。

池上限8、获取连接超时3秒；这不是吞吐量或可用性指标。不要把底层超时变成CLOSED。结果与已知限制见[Day15报告](../progress/day-15.md)。
