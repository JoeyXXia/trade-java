# Day42 第六周复盘

2026-12-31（北京时间）。先核对 Day41 结项 `5dab80aa5d0fbcaa31e17c3d6c8a37486b19d185` 的独立 [CI52747711743](https://github.com/JoeyXXia/trade-java/actions/runs/52747711743) completed/success，updated_at 为 2026-12-30T12:49:04Z。正常 fetch 后本地 HEAD 与 origin/main 均为该提交，无其他在途 Day42。用户 .gitignore、Java_Backend_Interview_2027、旧手册和生成脚本保留。

## 当前实现与最小方案

当前第六周已实现持久受理、Lua 入场、异步成单、同号恢复、确认后返还、新 epoch 重建以及受控负载实验。Day42 只做复盘与已有反例复验，不改运行代码、依赖、迁移、部署或 CI，不开始 Day43。

| 独立审查组 | 涉及文件 |
|---|---|
| 正确性复盘 | docs/architecture/week6-flash-sale-correctness.md：四种资源、Lua/SQL 状态表、时序与故障窗口 |
| 复现与证据 | docs/runbooks/day42-review.md；docs/reports/day42 的真实命令、结果、源码树与描述审查 |
| 版本入口 | v0.6-engineering.md、本进度、每日计划 Day42 入口、README；必要验收后工程标签 |

五项可观察验收条件：同号不重复扣减；Lua 后进程强杀可凭原号恢复唯一事件/订单；释放未知保留 SQL 资格、确认后只释放一次；新 epoch 保留已付款占用并拒绝旧消息/命令；性能摘要可逐项追溯原始 JSON，标签对象/目标可远程核对。最可能失败的边界是把 202 当成单、超时当回滚、已受理转化率当全请求成功率，以及给 INSTALLING 缺账本自动补满。

## 复盘与本机验证

复盘以现有源码逐项说明 INIT/STATUS、ADMIT/LOOKUP/RELEASE、INSTALL/CHECK/OPEN 和 SQL 本地检查点；列出强杀、丢回复、SQL 失败、迟到消息、取消墓碑、旧租约与重建的不确定窗口。原始测量沿用 Day41，不新增未经测量的性能数字。

本机于 09:02:17 完成已有 13 项真实引擎反例（Admission3、Orders2、Recovery7、Cluster1）和 14 项普通检查，失败/错误/跳过均 0，Maven 总耗时 4:21。四类耗时分别为 33.20/65.44/100.9/7.625 秒，包含各自夹具成本，不当作服务性能。真实引擎为 Docker Linux 29.9.3 与锁定 MySQL/Redis/MQ，Inventory/provider 为独立 JAR。测试源码/配置和断言未修改。

本次观察到 8 同号请求只扣 1 次、Lua 已提交后强杀实际 Trade JAR 仍按原号恢复唯一事件及库存效果、真实 MQ 消费回滚后 seek 重试只成 1 单、释放回复丢失时 SQL 仍持有资格、Redis 返回后 SQL 失败未重复加令牌，以及 FLUSHDB 后 1 个付款占用保留、新余额 1、旧消息未成单、4 个并发重建仅 1 次安装。缺已安装账本继续暂停，OPEN 丢回复后确认同计划再恢复。

[实际命令与日志摘录](../reports/day42/local-verification.txt)保留原标识与计数。上述恢复测试有提前到期、主动驱动和强杀注入，不代表默认自然恢复时限；Day41 自然推进负载报告独立引用。本日定向测试没有失败，不把历史故障改写为本日发生或已解决。历史生命周期告警、连接/池超时与释放失败继续保留。

对原始三组 JSON 重新核对 accepted+expectedRejected+httpErrors=callers、confirmed+released+unresolved=accepted，六档远程与三档本机各确认 4 单；[数据审查](../reports/day42/day41-data-audit.json)保存原文件 SHA256 和配置，不是新测量。[基线](../reports/day42/review-baseline.json)保存 backend/web/deploy/POM/.mvn/.github/scripts 的 Git 对象与历史标签；[描述及方法检查](../reports/day42/review-checks.json)记录性能表述审查与方法对应。未发现需删除的已发布数字型生产 QPS/SLA 结论，保留未来目标和真实失败，不伪造“已删除”的成果。

工程版本和远程候选 CI 状态将在取得真实结果后追加。第一周本人学习复现与 v0.1 仍待学习者记录。
