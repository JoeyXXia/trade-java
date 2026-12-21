# Day32 Nacos 与 Feign

核对总计划、每日计划、协作手册、Day1 约束和 Day31 的运行与验收。Day31 结项 3b45375 的 GitHub Actions 50298103494 已通过。工作区已有手册和 .gitignore 编辑，与本次工作隔离。

| 审查组 | 改动 |
|---|---|
| 服务发现与传输 | Trade 与库存模块 POM、独立 profile、Nacos Compose、Feign/LoadBalancer |
| 身份与追踪 | 库存命令入口、V20、Trade 派发与回执应用 |
| 真实验收 | 容器内 Nacos、真实 MySQL、独立库存进程反例、报告与运行说明 |

五项可观察条件为默认可不接入 Nacos、两个实例真实注册和按服务名选择、一个实例退出后继续查询原命令、伪造公网身份请求被拒而库存事实无变化，以及入口到库存回执的 trace 可按原命令核对。最脆弱的边界为注册表传播、远端已提交而 Trade 未确认时的实例更换、以及连接与读取设置被误当成业务结束期限。

保留 Day31 回环直连方案。开启 inventory-discovery 后，使用锁定 Spring Cloud 2025.0.3、Alibaba 2025.0.0.0、OpenFeign 4.3.3、Nacos 3.0.3。Trade 只发现，不注册；库存实例注册回环地址。Feign 与 LoadBalancer 的应用级自动重试关闭，已提交命令的查询和重发仍由 Saga 管理。Day33 治理单独安排。

## 验收过程

上午首次容器验收中，库存服务 8 项和库存 Saga 8 项通过。Nacos 3.0.3 容器在启动脚本要求初始化令牌时退出，发现测试尚未进入业务断言。同步补齐 Compose 和真实容器测试的三个初始化环境变量。运行时值由环境生成，CI 配置检查仅注入占位值并使用 `config --quiet`。修正后的 Compose 配置检查退出码为 0。

测试用独立 Trade 和 Inventory 数据库。实验通过 InnoDB 行锁延迟第一次库存写入，读取超时后释放行锁，并等待库存提交。确认第二个库存进程注册后再停止第一个进程，随后恢复派发，通过替换实例查询原命令。库存命令、库存事实、订单状态和 trace 均从各自数据库核对。这个实验使用测试 SQL 提前到期恢复任务，正常运行仍按 Saga 的退避时间调度。

[本机定向日志摘要](../reports/day32/local-targeted-summary.txt)记录 2026-12-21 北京时间 14:57:27 完成的修正后复测。Inventory 8 项、Trade Saga 8 项、Trade 发现 1 项与普通测试 12 项通过，失败、错误和跳过均为 0，Maven 耗时 4:00。真实的首次派发耗时 2,162 毫秒并报告 `INVENTORY_RESPONSE_UNKNOWN`。库存提交后，第一个实例退出。Trade 通过第二个实例读回原结果，订单进入 `PENDING_PAYMENT`，派发尝试 2 次，库存命令和库存事实各 1 条，预占数量为 2。公网用户令牌加伪造身份头返回 401，库存命令数保持 0。Trade 入口、命令、Inventory 回执和 Trade 订单事件的 trace 一致。未启用发现的 Day31 Saga 定向回归也通过。

验收范围限同机 Nacos 与回环库存实例。跨主机传输、生产注册表认证与 HA、响应总读体期限和整站容量仍待验证。历史库存连接池超时等限制继续见 [Day31 进度](day-31.md)。

[发现与恢复运行说明](../runbooks/day32-discovery.md)
