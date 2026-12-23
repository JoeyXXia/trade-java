# Day35 第五周复盘

2026-12-23（北京时间）。Day34 已验收的源码为 `542c2a8`，结项为 `536d42d`。结项文档独立 [CI 51006463021](https://github.com/JoeyXXia/trade-java/actions/runs/51006463021) 已取消，源码两轮 [CI 51001997710](https://github.com/JoeyXXia/trade-java/actions/runs/51001997710) 成功。工作区已有手册与 .gitignore 修改，沿用其当前内容。

本次按 Day35 整理拆分前后复杂度、耗时与一致性差异，画实际服务图并归档 v0.5 工程版本。运行已有反例核验事务边界。第一组为架构复盘和服务图，第二组为运行说明和复现证据，第三组为版本说明、计划入口和工程标签。

五项可观察条件为单体 Outbox 失败使本地事实回滚、Trade 命令追加失败时未发 HTTP、库存已提交而 Trade 确认失败可被观察、恢复仍用同一命令而没有第二次预占，以及 v0.5 目标提交有可核对的必要验收。最可能误判的边界是将调用超时视为远端回滚，或将不同测试集合的耗时视为服务性能对比。

## 复现与核对

本次复现于 08:57:36 完成，用时 4:03，4 项真实集成和 14 项普通测试通过，失败、错误、跳过各 0。方法筛选只选中 Trade 的单体回滚 1 项、Saga 两个窗口 2 项、真实发现恢复 1 项，其他模块没有选择 IT。普通测试照常执行。观察到真实库存提交、Trade 确认回滚、原 ID 回查恢复，以及 Nacos 重启后的恢复。调用截止场景本次观察为 2,562 毫秒。 [复现摘要](../reports/day35/reproduction-summary.txt)

按 Git 的指定路径重新统计源码，Trade/Inventory/Provider 的主 Java 文件由 v0.4 的 69/0/9 变为 Day34 的 80/3/9，Trade 迁移文件由 18 变为 21。backend/web/deploy 的 Git 树指纹已记录。 [复盘基线](../reports/day35/review-baseline.json)

新文档的相对链接检查通过，`git diff --check` 通过。版本目标须在远程验收完成后记录，标签发布结果单独归档。

候选 `90ee1eb` 的 CI 51214226006 第一轮完整回归通过，耗时 12:56。第二轮在集成作业启动约 25 分 16 秒时显示 cancelled，日志没有给出第二轮完成结果。当前工作流预算为 25 分钟。为容纳已有两轮完整测试，将 integration 的预算调整为 30 分钟，测试命令、两轮次数和断言沿用原配置。 [被取消作业摘要](../reports/day35/cancelled-ci-summary.txt)

[服务图与复盘](../architecture/week5-service-extraction-review.md) · [复现命令](../runbooks/day35-review.md) · [工程版本说明](../releases/v0.5-engineering.md)
