# Day14：第二周工程复盘

2026-12-02（上海），工作日自动任务。开工d036662，本地与origin/main一致，Day13实现及必要验收已完成。原.gitignore、docs/handbook、scripts/build_handbook.py修改保留；本轮只Day14，不写支付、MQ发布器、迁移、前端或PDF。

## 现状、最小方案与验收

Day8–13已有目录、库存、券/金额快照、幂等订单与落库Outbox；Day13已有真实响应丢失与刷新重试证据。复盘按总计划的模块化单体、MySQL事实源、显式迁移、真实引擎和未测不填约束进行，不用当前工程标签代替用户个人复现。

两组可独立审查改动：OrderCreationIT补跨表SKU/数量及Outbox字段一致性、输出失败前后去敏事实；week2-order-model.md和day14-review.md维护ER/规则/事务边界，配本报告、原始日志和README/计划入口。没有新测试用例数或依赖，新增的是已有5项订单IT的有效后置断言与事实展示。

五个验收条件：价格/库存逐行双向一致；Outbox ID/订单/金额/币种一致且NULL缺字段不能漏报；第二SKU失败与最后Outbox失败前后全部事实相同；确定失败后同键重试成功、成功同键并发仍一单；ER区分物理FK与逻辑关联，未实现支付/投递状态不能升级为完成。

最易失败边界是只看余额漏掉错SKU/错数量、SQL三值逻辑忽略缺失JSON字段、把AUTO_INCREMENT空洞当作部分提交，以及把Outbox存在误当MQ送达。新增断言完整回归于15:00:25（上海）BUILD SUCCESS，65项真实容器IT与5项普通后端测试，0失败/错误/跳过，见[backend.txt](../reports/day14/backend.txt)。审查又收紧Outbox JSON字段的NULL安全比较并补充金额快照事实；最终定向5项订单IT及5项普通后端测试于15:02:11（上海）通过，见[order-verified.txt](../reports/day14/order-verified.txt)。没有新增用例数量，也不重复计算复验。

## 复盘产物与取舍

[第二周ER与规则](../architecture/week2-order-model.md)按V5–V9及当前源码维护两张关系图和事务时序。价格/库存逻辑order_id没有强制引用trade_order，不伪造现有物理外键；真实创建由协调器同事务关联并由新增断言验证。复用不可变价格明细，固定10元运费，不另建可能漂移的金额副本。

[复现手册](../runbooks/day14-review.md)解释T02/T04、最后Outbox失败以及失败键/成功键的差别。保留Day10池超时、Day11有界陈旧、Day12安全补丁与中危审计问题。Day13浏览器证据保留原日期，本日不声称再次操作浏览器。

工程v0.2以本地和远程必要验收为条件，实际标签见最终交付；不填写未测结果。个人学习清单、第一周v0.1及学习者讲解仍待本人完成，与工程基线分开，不补造个人成绩。

## 实际数据库事实

[order-facts.json](../reports/day14/order-facts.json)逐行解析最终日志的5个DAY14快照，未补填观测数据。两种故障的before/after在JUnit中整体比较相等：订单、价格头/行、预占头/行、RESERVE流水、幂等映射、Outbox均0；已领取券仍AVAILABLE=1，两个SKU物理10、预占0、可用10、版本0。失败后同键把B数量从11改为1重新申请成功（失败没有绑定摘要），留下订单/价格头/库存头/映射/事件各1、两条价格/库存明细和两条RESERVE流水；A预占2、B预占1，版本均1，券RESERVED=1，应付4500分。成功键原内容重放/异内容冲突由同一套T02用例验证，不混为失败重试。

本轮没有真实测试失败，CHECK故障为主动注入且按预期503回滚，未伪造成生产事故。前端与生产代码无改动，本地未重新跑前端或浏览器，不把Day13的22项/截图冒充本日新测。远程CI与v0.2标签见最终交付。

## 最终交付与工程v0.2

测试[3edb6e5](https://github.com/JoeyXXia/trade-java/commit/3edb6e5)与复盘[8fab2bd](https://github.com/JoeyXXia/trade-java/commit/8fab2bd)正常推送main。[Actions 46829645931](https://github.com/JoeyXXia/trade-java/actions/runs/46829645931)绑定8fab2bde86b0ce7e1b151e4cf60711ed2e4fbe84，checks和integration均success，两个真实容器回归循环成功；run记录更新时间2026-12-02 15:10:58（上海）。远程前端测试/构建/审计门槛实际成功，不宣称零漏洞。见[步骤证据](../reports/day14/github-actions.json)。查询一度遇连接器传输与匿名API配额问题，恢复后经连接器的作业和run元数据交叉核验；这不是业务测试失败。

按Day14计划，在上述条件满足后创建并推送注解标签[v0.2](https://github.com/JoeyXXia/trade-java/tree/v0.2)，远端解引用同一已验证SHA；对象f3ba960d6bf33d429173a84f54df9044034213bb，见[标签证据](../reports/day14/version-tag.json)。未移动或覆盖旧标签。v0.2是Git工程基线，现有Maven开发快照版本沿用；不表示支付/MQ已实现，也不是个人学习合格记录，v0.1未补签。

后续只补录CI/标签证据，测试和实现与该验证SHA一致，不把补录提交自身或标签推送新触发的运行冒称为已经完成的CI。Day14工程复盘与必要验收完成；自动任务更新进度基线，下一轮再核对Day15。其他项目、PDF和原有未提交工作保持原样。
