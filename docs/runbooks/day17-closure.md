# Day17 超时关闭

沿用Day16 database,payments配置及独立provider进程，显式迁移至V11。订单创建15分钟后到期；每60秒扫描最多50条到期待支付或CLOSING。配置 `commerceflow.payment.closure-sweep-ms` 可调整扫描周期（测试设3600000禁用短周期干扰），到期窗口固定15分钟。

无需额外公网关单接口。服务内OrderClosure先锁定本地CLOSING并提交，再以固定pay_order_ID向提供方close/GET。确认PAID则验签并完成付款；确认CLOSED才释放。超时/503/查询未知维持CLOSING，后续扫描重试。页面刷新可见关闭确认中或已关闭，CLOSING不提供付款按钮。

若提供方长期不可达，先恢复原提供方和数据库，再等待扫描；不要直接改Trade CLOSED或手动释放库存券。关闭先于创建时提供方保留永久墓碑，迟到创建无法恢复付款。关闭重复执行以本地终态及库存状态幂等；本地释放失败时回滚，保留CLOSING重试。

扫描是单实例顺序处理，每次最多50条且HTTP可能逐项等待；多实例依赖行锁/固定意图和幂等，不声称高吞吐、公平性或严格实时到期。当前没有重试退避、死信和运营人工仲裁页。

验证：根目录启用真实Docker运行 `./mvnw.cmd -B -ntp -Pintegration verify`。定向 `-pl backend/trade-service -Pintegration '-Dit.test=OrderClosureIT' verify` 前需先根目录打包provider JAR。故障注入只允许测试隔离库。
