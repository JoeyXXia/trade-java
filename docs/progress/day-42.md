# Day42 第六周复盘

2026-12-31（北京时间）。先核对 Day41 结项 `5dab80aa5d0fbcaa31e17c3d6c8a37486b19d185` 的独立 [CI52747711743](https://github.com/JoeyXXia/trade-java/actions/runs/52747711743) completed/success，updated_at 为 2026-12-30T12:49:04Z。正常 fetch 后本地 HEAD 与 origin/main 均为该提交，无其他在途 Day42。用户 .gitignore、Java_Backend_Interview_2027、旧手册和生成脚本保留。

## 当前实现与最小方案

当前第六周已实现持久受理、Lua 入场、异步成单、同号恢复、确认后返还、新 epoch 重建以及受控负载实验。Day42 原计划只做复盘与已有反例复验；实际候选 CI 新发现 ws 高危，补前端开发依赖锁文件的单项补丁以恢复既有发布门槛。不改业务代码、迁移、部署或 CI，不开始 Day43。

| 独立审查组 | 涉及文件 |
|---|---|
| 正确性复盘 | docs/architecture/week6-flash-sale-correctness.md：四种资源、Lua/SQL 状态表、时序与故障窗口 |
| 复现与证据 | docs/runbooks/day42-review.md；docs/reports/day42 的真实命令、结果、源码树与描述审查 |
| 版本入口与发布门槛 | v0.6-engineering.md、本进度、每日计划 Day42 入口、README；候选 CI 所需 ws 锁文件补丁；必要验收后工程标签 |

五项可观察验收条件：同号不重复扣减；Lua 后进程强杀可凭原号恢复唯一事件/订单；释放未知保留 SQL 资格、确认后只释放一次；新 epoch 保留已付款占用并拒绝旧消息/命令；性能摘要可逐项追溯原始 JSON，标签对象/目标可远程核对。最可能失败的边界是把 202 当成单、超时当回滚、已受理转化率当全请求成功率，以及给 INSTALLING 缺账本自动补满。

## 复盘与本机验证

复盘以现有源码逐项说明 INIT/STATUS、ADMIT/LOOKUP/RELEASE、INSTALL/CHECK/OPEN 和 SQL 本地检查点；列出强杀、丢回复、SQL 失败、迟到消息、取消墓碑、旧租约与重建的不确定窗口。原始测量沿用 Day41，不新增未经测量的性能数字。

本机于 09:02:17 完成已有 13 项真实引擎反例（Admission3、Orders2、Recovery7、Cluster1）和 14 项普通检查，失败/错误/跳过均 0，Maven 总耗时 4:21。四类耗时分别为 33.20/65.44/100.9/7.625 秒，包含各自夹具成本，不当作服务性能。真实引擎为 Docker Linux 29.9.3 与锁定 MySQL/Redis/MQ，Inventory/provider 为独立 JAR。测试源码/配置和断言未修改。

本次观察到 8 同号请求只扣 1 次、Lua 已提交后强杀实际 Trade JAR 仍按原号恢复唯一事件及库存效果、真实 MQ 消费回滚后 seek 重试只成 1 单、释放回复丢失时 SQL 仍持有资格、Redis 返回后 SQL 失败未重复加令牌，以及 FLUSHDB 后 1 个付款占用保留、新余额 1、旧消息未成单、4 个并发重建仅 1 次安装。缺已安装账本继续暂停，OPEN 丢回复后确认同计划再恢复。

[实际命令与日志摘录](../reports/day42/local-verification.txt)保留原标识与计数。上述恢复测试有提前到期、主动驱动和强杀注入，不代表默认自然恢复时限；Day41 自然推进负载报告独立引用。本日定向测试没有失败，不把历史故障改写为本日发生或已解决。历史生命周期告警、连接/池超时与释放失败继续保留。

对原始三组 JSON 重新核对 accepted+expectedRejected+httpErrors=callers、confirmed+released+unresolved=accepted，六档远程与三档本机各确认 4 单；[数据审查](../reports/day42/day41-data-audit.json)保存原文件 SHA256 和配置，不是新测量。[基线](../reports/day42/review-baseline.json)保存 backend/web/deploy/POM/.mvn/.github/scripts 的 Git 对象与历史标签；[描述及方法检查](../reports/day42/review-checks.json)记录性能表述审查与方法对应。未发现需删除的已发布数字型生产 QPS/SLA 结论，保留未来目标和真实失败，不伪造“已删除”的成果。

## 候选 CI 新发现与最小修正

三组文档提交为 `58199c9bc6d2464eac20ae7013aac204180cba83`、`471b66bdb56b8a84d4e04fe9ee8391c692056c9b`、`b41599ded49e43d9bd05ac20c988cca8899de37c`，已正常推送 main。该候选 [CI52875607945](https://github.com/JoeyXXia/trade-java/actions/runs/52875607945) attempt1 checks163691510996 **失败**，integration163692239994 **跳过**；后端普通检查、前端 33 项及构建 4.40 秒通过，但 npm 报 4 moderate + 1 high，审计退出 1，完整真实回归未开始。[原日志摘录](../reports/day42/ci-initial-audit-failure.txt)保留，不算整体验收通过。

依赖链是 `jsdom27.4.0 → ws ^8.18.3`，锁定 ws8.23.0。两份官方公告均列 8.x 的 8.23.2 为修复版本：[内存保留公告](https://github.com/advisories/GHSA-rx28-c24h-x234)、[帧解析公告](https://github.com/advisories/GHSA-w7p6-25gg-jppr)。仅运行 `npm update ws --package-lock-only --ignore-scripts --no-audit --no-fund`，在原范围内解析到官方 [ws8.23.4](https://github.com/websockets/ws/releases/tag/8.23.4)。锁文件仅该包 version/resolved/integrity 三字段变化；package.json、其他包、Node/npm 和 CI high 门槛不变，不批量 npm audit fix。该项属于本日发布检查必要修正。

补丁后的本机前端使用 Node22.14.0/npm10.9.0，10 文件 33 项通过，构建 6.77 秒，high 审计退出 0（0 high/critical、4 moderate）。[前端实际摘录](../reports/day42/frontend-verification.txt)、[单包与三字段差异核验](../reports/day42/frontend-patch-verification.json)和[审计原 JSON](../reports/day42/frontend-audit-after.json)均保留。本机 npm ci 使用 ignore-scripts，远程仍按既有标准 npm ci 另行验收。除 web/package-lock.json 外，backend/web/deploy/POM/.mvn/.github/scripts 与 Day41 基线没有变更；初始文档候选树指纹不被这次补丁覆盖改写。

## 最终远程验收与 v0.6

修正提交 `ed9afc5fc7ce18f30e703a4d3b6ddea7f239b884` 已正常推送 main。[CI52876297301](https://github.com/JoeyXXia/trade-java/actions/runs/52876297301) attempt1 completed/success，updated_at 为 2026-12-31T01:49:28Z（北京时间 09:49:28），checks163693822097、integration163694428057 均成功。标准 npm ci 后前端 10 文件 33 项、构建 4.05 秒、原 high 审计门槛通过，仍 4 moderate；两轮完整回归分别用时 **19:15 / 18:16**，各 Trade196、Inventory8、Provider8 共 **212 项真实 IT 和 14 项普通检查**，逐类失败/错误/跳过均 0。[逐类计数 JSON](../reports/day42/ci-verification.json)与[实际日志摘录](../reports/day42/ci-final-summary.txt)保留。

完整回归照常执行既有负载类，未另设新压测方案。第一轮 100/200/500 档受理 9/14/19、429 为 91/186/481，第二轮受理 6/12/13、429 为 94/188/487；六档各确认 4 单，分别释放 5/10/15、2/8/9，系统错误/未决均 0。实际原始 JSON 分别在 [本次 CI1](../reports/day42/ci-round-1-load.json)与[本次 CI2](../reports/day42/ci-round-2-load.json)，不会替换复盘引用的 Day41 原文件或当作生产容量证明。

旧库存 500 梯度本次两轮均 125 成功、375 库存不足，成功的 125 个唯一预占订单全部释放对账。本次没有池超时不抹掉 Day41 的 32 次和更早失败；日志仍有 36 行匹配 scheduled task error、162 行匹配 closed connection，行数不是独立事故数，未宣称修复。首次审计失败和集成跳过也保留。

必要验收通过后，于北京时间 **09:51:10 创建并正常推送**注释工程标签 [v0.6](https://github.com/JoeyXXia/trade-java/tree/v0.6)，09:51:15 前已确认远端对象 `d7e94c23bf5458bd6e76d0089faab0c8e9de855d`，peeled 提交为已通过完整 CI 的 `ed9afc5fc7ce18f30e703a4d3b6ddea7f239b884`。v0.2–v0.5 对象与目标再次实核未变。确切 tagger 时间、远端对象和树指纹见[版本证据](../reports/day42/release-evidence.json)。结项只补文档与真实日志，不改已受测的业务、测试、锁文件、部署和工作流。标签触发的独立 [CI52881779316](https://github.com/JoeyXXia/trade-java/actions/runs/52881779316) 目前在途，结项文档 CI 也与上述源码成功分开跟踪，不预填其结果。

Day42 工程及必要验收完成，下次先核对独立检查和在途工作，再推进 Day43；本轮不提前引入监控服务。第一周本人学习复现与 v0.1 仍待学习者记录。PDF/旧手册、.gitignore 和其他定时任务未改动。
