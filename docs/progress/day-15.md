# Day15：独立模拟支付提供方

2026-12-02（上海），工作日第二轮任务。开工9770335，本地与origin/main一致，Day14复盘与工程v0.2已验收。只做Day15，不做Trade回调/支付页/券核销/关单补偿、退款或MQ。原.gitignore、docs/handbook、scripts/build_handbook.py修改保留；PDF与标签不动。

## 当前实现、最小方案与边界

原payment-simulator仅独立健康JAR，Trade已有订单/预占/价格/Outbox。沿用前四周单体与独立提供方的数据边界、显式迁移、真实MySQL，不共享Trade Repository或schema。复用锁定版本的JDBC、Hikari、Connector、Flyway和Testcontainers，没有新框架/BOM升级。

三组改动：payment-simulator提供方profile/本schema V1/HTTP状态机/HMAC；deploy/provider独立Compose与账号脚本、环境初始化/迁移/签名工具及CI配置验证；ProviderIntentsIT、此报告、运行手册和README/计划入口。

五个验收条件：同固定ID同内容创建重放，异内容/另ID绑定相同订单冲突；关闭先于创建持久化CLOSED墓碑，迟到创建/pay不能恢复；pay重试与close-after-paid返回同一收款凭据，pay/close竞争只有一个终态；签名绑定路径/正文/时间、nonce跨进程防重放；真实runtime账号不能DDL/读Trade schema，独立JAR读取同一持久账本且账本写失败回滚PAID。

最易失败边界是未知ID关闭、不同HTTP重试换业务ID、签名原始字节变化、并发终态、跨schema权限及超时误当关闭。完整配置/协议见[运行手册](../runbooks/day15-provider.md)。

## 实际失败与修正

普通verify默认profile通过，见[compile.txt](../reports/day15/compile.txt)。首轮提供方IT未进入业务逻辑，失败在Testcontainers对带digest镜像的兼容标记；按已有Trade测试方式为同一个锁定官方MySQL镜像声明asCompatibleSubstituteFor，不换版本、不跳过容器，见[provider-initial.txt](../reports/day15/provider-initial.txt)。

随后8项真实提供方IT和2项普通HTTP测试成功，独立打包JAR子进程查询持久PAID凭据并验证共享nonce拒绝重放，见[provider-retry.txt](../reports/day15/provider-retry.txt)。审查修正时间/路径负例的独立性，防止用错路径掩盖时间窗口断言。

增加Windows PowerShell签名工具实测后失败，见[provider-verified.txt](../reports/day15/provider-verified.txt)：env解析只允许字母/下划线，漏掉PROVIDER_SIGNING_KEY_BASE64的数字，导致空密钥。修正为允许合法变量名中的数字，不放宽密钥强度或签名校验。此失败只在工具互操作验收，不是收款状态回滚失败。最终完整回归已实际执行部署账号初始化脚本及修正后的Windows工具，于2026-12-02 16:30:34（上海）BUILD SUCCESS：Trade 65项既有IT、提供方8项新IT以及5项普通后端测试，合计78项，0失败/错误/跳过。见[backend.txt](../reports/day15/backend.txt)，DAY15两行证明独立JAR持久凭据、跨进程nonce与Windows签名工具真实成功。Linux CI不执行Windows专属PowerShell分支，不冒充跨平台工具认证。

## 验证范围

ProviderIntentsIT在隔离MySQL启动时复制并执行deploy/provider/10-provider-users.sh，migrator显式执行本模块V1。额外创建仅测试用Trade sentinel表，runtime跨schema读取与CREATE TABLE均拒绝；不读取实际Trade数据。签名密钥、DB密码随机生成，临时工具env在finally删除，应用默认无可用密钥。

[Compose验证](../reports/day15/compose.txt)通过；PowerShell三脚本Parser检查与bash -n通过，未启动开发Compose或生成开发.env，不把静态config检查当成真实启动成功。独立JAR进程、真实HTTP与DB权限由IT另行验收。

每例对账PAID意图恰有一份收款、非PAID没有收款，账本JSON意图/流水/金额匹配数据库；主动CHECK故障只在隔离schema，清除后可原ID重试，不在开发库注入。

## 未实现与风险

提供方只保存自己的意图与收款，orderId是外部逻辑键，不验证Trade金额；可信Trade接入仍须取权威订单快照。没有Trade回调、UI支付、库存/券动作、退款、延迟/乱序投递或提供方Outbox relay。HMAC只是本地模拟可信调用协议，不是生产支付认证方案；时钟±60秒、单密钥无轮换，详情见手册。

没有填写QPS/P95等未测数据，保持既有本机连接池与缓存限制。v0.2标签不移动，个人学习清单仍待本人完成。Day16未开始。

## GitHub交付

实现[847886e](https://github.com/JoeyXXia/trade-java/commit/847886e)、测试[51a0357](https://github.com/JoeyXXia/trade-java/commit/51a0357)、报告[b79a402](https://github.com/JoeyXXia/trade-java/commit/b79a402)正常推送main，无强推或空提交。[Actions 46842960657](https://github.com/JoeyXXia/trade-java/actions/runs/46842960657)绑定b79a402148be01e320db62e87431e8799adf7b66，checks及integration均success；包含提供方Compose配置、默认健康启动、既有前端测试/构建/审计门槛及两轮真实容器回归，run记录更新时间2026-12-02 16:44:10（上海）。见[实际步骤证据](../reports/day15/github-actions.json)。查询遇临时连接器传输错误后经作业查询及run元数据交叉核验，不凭本地成功推断远程通过。

之后仅补录CI文档，业务实现与已验证SHA一致，不把补录提交本身宣称为已验收SHA。Day15工程与必要验收已完成；下次重新核对最早未完成Day，时间设置不变，其他项目与PDF任务不改。
