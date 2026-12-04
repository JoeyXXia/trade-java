# Day16：支付回调（本地验收通过）

2026-12-03，上海。基线 f69c949，远端核对与本地一致。继续现有 Day16 在途代码，仅本日范围，不推进 Day17。原有 .gitignore、docs/handbook 和 scripts/build_handbook.py 不纳入。

当前已有 Day15 独立提供方，Trade 订单/预占/价格快照和 ORDER_CREATED。最小方案分三组：V10 支付映射/唯一流水/PAID 和券 USED 同事务 Outbox；独立 HMAC 校验、固定意图 HTTP 客户端及回调 API；支付页、负例、真实容器验证和运行说明。没有添加服务、框架或升级依赖。

验收条件：重复并发只写一次流水/ORDER_PAID；伪造或金额币种错误无业务影响；流水不能跨订单复用；Outbox 末尾写失败回滚 PAID/USED/流水；提供方异常保留原意图和预占供重试。主要边界：提供方成功而本地事务失败、签名字节变化、重复事件内容冲突、并发锁顺序。支付确认不扣实物库存。

已实现接口和页面，普通 Maven verify 通过（compile.txt）；前端原22项与构建通过（frontend.txt），新增支付页未知结果/刷新测试后23项通过（frontend-retry.txt）。支付页只提交订单路径，不提交金额；回调只开放精确 POST 路径并要求独立签名。prepare 本地事务提交后才发 HTTP 请求，失败后保留相同意图。

真实容器首轮因沙箱拒绝 Docker named pipe 失败（backend.txt）；授权重试已启动 Docker/MySQL，结果待核对（backend-retry.txt）。测试文件初次生成受 Windows python 应用别名阻断，改用 PowerShell 生成，没有跳过容器。新增 PaymentFlowIT 使用测试签名凭据直接调用真实 Trade HTTP + MySQL，不冒充真实提供方端到端付款。

上述是实施过程的待办记录，最终结果以下节为准。未测性能不填，个人学习复现仍由本人完成。

## 最终本地验收

完整回归 backend-retry.txt：Trade69项IT、提供方8项IT、7项普通测试通过，0失败/错误/跳过。新增独立JAR闭环后定向复验 payment-final.txt：6项PaymentFlowIT通过；含真实提供方503约束故障、Trade保留PENDING_PAYMENT/RESERVED与固定意图，解除故障后同订单PAID。此503测试不是实测网络超时。支付签名负例凭据由测试端构造；真实付款另由独立JAR提供真实签名。两个MySQL容器分别承载Trade与提供方，应用不共享Repository或跨库访问；测试账户用于隔离容器初始化，不冒充部署最小权限复验。提供方部署账号权限沿用Day15证据。

前端23项通过，vue-tsc/Vite构建通过。未做本日真实浏览器人工验收、网络超时故障注入、性能测量、远程CI核验；不宣称这些通过。Day17关闭仲裁、自动回调投递器、退款均未实现。GitHub 已分三组正常提交推送：实现28a016c、测试e3de241、报告e1be9d0；已核对远端main与e1be9d0完整SHA一致。远程CI尚未核验；本日功能本地验收通过，未核验项如上保留。

## 远程验收补录（2026-12-04）

已核对 [Actions 47062131483](https://github.com/JoeyXXia/trade-java/actions/runs/47062131483)，绑定 `be6cc71ab86b45c931467b8c02869897142496f8`，最终 completed/success，更新时间2026-12-03 16:03:41（上海）。checks 与 integration 作业均 success；工作流包含前端测试/构建/high 审计门槛、Compose配置验证及两轮真实Docker集成回归。见 [GitHub作业与步骤证据](../reports/day16/github-actions.json)。审计门槛成功不等于零漏洞。

连接器查询遇传输失败，改用公开 GitHub API 成功读取并交叉核对run与jobs。补录前fetch确认本地与origin/main无分叉。此轮只完成Day16的远程交付收尾；Day17尚未开始。此前“远程CI尚未核验”是当时记录，以本节为最新结论。补录文档提交不冒充被此run验证的代码SHA。个人学习、真实浏览器人工复现和网络超时故障注入状态保持原报告。
