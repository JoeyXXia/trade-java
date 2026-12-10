# Day21：第三周支付与退款工程复盘

2026-12-10上海，基线4477a9e；Day20真实浏览器与两轮远程验收已有归档。原.gitignore、docs/handbook、scripts/build_handbook.py保留。本日只复盘、记录真实成功/失败恢复演示，不提前Day22/MQ，不修改业务、依赖、迁移、前端或历史PDF。

## 当前实现、最小方案与验收

已有独立provider固定意图/墓碑/收退款账本、Trade支付/关闭/退款/履约/验收及本地Outbox。两组可审查改动：既有RefundFlowIT/ReturnFlowIT输出去敏跨阶段数据库事实及终端录制；week3-payment-refund-model.md、day21-review.md与本报告/入口。没有增加测试用例数或放宽断言。

五个可观察条件：远端已退款而本地未知时保留预占；同退款号查询恢复且远端数量不增；本地成功事件只写一次；退货确认后physical恢复一次/验收唯一；时序图对应真实事务提交点和固定业务ID。最可能失败边界是把EOF/TCP ACK当事务结果、重新生成业务ID、跨服务事务想象，以及用个人学习标签替代工程证据。

## 本轮实际演示

命令见运行手册；定向两项真实IT于2026-12-10 15:04:56（上海）BUILD SUCCESS，2项IT和5项普通Trade测试通过，0失败/错误/跳过，见review.txt。独立provider JAR和真实MySQL沿用现有锁定版本；未跑整套容器/前端/浏览器，不把Day20证据当本日新测，也不重复累加同一用例。

review.cast为实际stdout按本轮Stopwatch记录的asciicast v2；success.cast/failure.cast从对应测试的Running到结果行截取并归零时间轴，未伪造终端输出或视频。recordings.json记录数量/时长/SHA-256，facts.json解析三条原始DAY21输出。录制时长只是终端播放时间，不是性能基准。播放器可打开cast，文本也可直接复查，不上传外部服务。

失败恢复两帧来自同一隔离订单：响应丢失时order=PAID，refund_order_1=REQUESTED，providerRefundCount=1，physical=10/reserved=2，refundEvents=0；sweep查询恢复后同退款号SUCCEEDED，provider数量仍1，physical=10/reserved=0，refundEvents=1。代理实际等远端提交后丢弃响应，现有断言检查调用方异常和持有资源；恢复走GET原退款号，不是换号再退款。

成功演示是另一套隔离fixture（同为order1不表示同一数据库）：真实付款、拣货/发货、退款和退货验收后order=PAID，履约SHIPPED，退款SUCCEEDED/RECEIVED，physical=10/reserved=0，receipt=1，时间线有建单/支付/发货/退款/验收。该用例没有签收，不虚构DELIVERED；完整签收浏览器链路是Day20原日期证据。

## 复盘结论与未完成边界

时序文档区分provider与Trade事实、SQL事务与RPC、固定业务ID与每次新nonce。结果未知不能释放：外部可能已提交，而释放会导致已付订单库存可再次售卖或重复退款。只允许确认CLOSED后关单释放，或确认退款成功后的正确分支；发货后须再等实际验收。

明确披露：流式响应未测全程读截止；每轮50条扫描无公平/退避保证；关单过期券仍回AVAILABLE但Pricing有效期校验拒绝使用，EXPIRED状态未完成；部分Outbox事件统一版本字段待relay前审查；本机池超时/释放失败限制保留。完整消息投递、Inbox及服务拆分均未实现。这些不是生产合格声明。

个人独立讲解、亲自负例复现与v0.1仍待本人完成。v0.3若创建，仅按既有v0.2约定作为工程复盘基线，不冒充个人成绩；需本地和远程验收真实通过，标签不得覆盖旧引用。目前远程本轮与标签待交付核对。Day22未开始。

## 最终远程验收与工程v0.3

实现/演示提交[d3f69b0](https://github.com/JoeyXXia/trade-java/commit/d3f69b0)、复盘[b27f296](https://github.com/JoeyXXia/trade-java/commit/b27f296)已正常推送。[Actions48493386853](https://github.com/JoeyXXia/trade-java/actions/runs/48493386853)绑定b27f29695d4801cff45988ad501fa75618ff2370，completed/success，更新时间2026-12-10 15:22:44（上海）。checks/integration均成功，实际日志两轮Trade94项IT、0失败/错误/跳过、BUILD SUCCESS，耗时5分42秒、5分15秒；每轮均出现DAY21丢失响应/查询恢复/成功退货三阶段事实，provider数量保持1。远程fixture订单3/4与本地订单1是不同隔离库，不跨运行混用ID。完整步骤与摘录见github-actions.json。

录制事实与三份cast的SHA-256已再次核对，无新增用例数；远程checks包含原有前端测试/构建/high审计门槛，不宣称本地本日又跑了前端或零漏洞。首次读取run有连接器传输错误，随后成功核验，不以查询错误推断CI失败。

满足工程本地/远程条件后，按既有v0.2约定创建全新注解标签[v0.3](https://github.com/JoeyXXia/trade-java/tree/v0.3)。实际tag对象4f9a348ae7e25d1ed98a963d834c402c00384f71，远端解引用b27f29695d4801cff45988ad501fa75618ff2370，与验收SHA一致，见version-tag.json。没有强推/覆盖旧标签，Maven开发快照版本不变；该标签明确是工程基线，个人独立讲解/亲自复现仍待本人完成，v0.1未补签。注解中披露容量、超时、券状态及消息契约限制。

后续仅补录文档，不能把补录提交或标签推送可能触发的新运行冒称为本run已验证。Day21工程复盘与必要验收完成；下一轮核对后才做Day22。历史PDF、手册及其他项目任务不改。
