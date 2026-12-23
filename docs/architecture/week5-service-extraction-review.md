# 第五周服务拆分复盘

复盘范围为工程 v0.4 到 Day34。单体基线为 `9ab815329dee6e37f22d877d90efc8407c47812a`，本次核对的 main 为 `536d42d581e42d51e78153b7118faa9e0ce3fb70`。源码证据与 [Day35 复现记录](../progress/day-35.md)相互对应。

## 当前服务与数据流

```mermaid
flowchart LR
    UI["Vue 买家与管理界面"] --> T["Trade 订单、价格、券、支付确认、履约"]
    T --> TD[("Trade MySQL")]
    T --> R[("Redis 商品缓存")]
    TD --> S["库存 Saga 持久命令与租约"]
    S --> F["回环直连 / Feign 服务名调用"]
    F --> I["Inventory 库存命令与回执"]
    I --> ID[("Inventory MySQL")]
    F -. "发现 inventory-service" .-> N["Nacos"]
    I -. "注册回环实例" .-> N
    T --> P["模拟支付提供方"]
    P --> PD[("Provider MySQL")]
    P -->|"签名支付与退款结果"| T
    TD --> O["订单通知 Outbox relay"]
    O --> MQ["RocketMQ"]
    MQ --> C["Trade 通知 Inbox"]
    C --> TD
    A["管理员核对与原命令重试"] --> T
```

库存恢复走 HTTP 命令与库存持久回执。Inventory 的库存审计及结果事件保存在自身数据库。现有消息消费配置位于 Trade，承担订单通知 Inbox。图中的 Nacos、Redis、MQ 按对应 profile 启用。完整组合包含三个业务 Java 进程和各自数据边界。

## 从一次本地提交到两个独立提交

| 关注点 | v0.4 单体库存路径 | Day34 远程库存路径 |
|---|---|---|
| 创建入口 | `OrderService.create` 调用本地 `InventoryReservations.reserve` | 同入口生成 `RESERVING` 和库存命令 |
| Trade 提交 | 订单、券、快照、本地预占、幂等键、订单 Outbox 同事务 | 订单、券、快照、幂等键、库存命令同事务 |
| 库存提交 | 由 Trade 同库事务管理 | Inventory 独立事务提交预占、流水、原命令回执 |
| 待支付 | 本地提交后返回 `PENDING_PAYMENT` | Trade 验证库存回执并提交确认后进入 `PENDING_PAYMENT` |
| 失败后果 | 本地事务异常回滚已写事实 | Trade 未确认时库存可能已经提交 |
| 重试身份 | 用户、操作、幂等键与请求摘要 | 用户幂等键加持久库存 commandId、版本、回执 |
| 取消 | 同库释放与状态转换 | 新释放命令、库存版本与释放墓碑、确认后推进 |
| 人工核对 | 本地 SQL 核对 | 分时读取 Trade、库存回执与签名支付事实 |

支付模拟器在 v0.4 已独立存储。第五周新增的是库存的独立数据边界、远程恢复和治理。付款仍只确认预占。发货同时减少实物与预占，退款及退货沿各自库存确认路径推进。

## 一个实际的事务反例

`InventoryReservationSagaIT.localApplyFailureKeepsRemoteReceiptRecoverableAndReplaysNoStock` 在 Trade 命令表设置测试约束，拒绝将原命令标为 APPLIED。Inventory 已经接受并提交一件预占，Trade 确认事务随后回滚，订单保持 RESERVING，订单通知尚未产生。

恢复测试约束并让同一命令再次到期，relay 首先按原 commandId 查询。库存回执确认后 Trade 进入待支付，预占仍为一件。后续取消也经独立释放命令确认。这条证据说明 Trade 的 Spring 事务管理器只管理其本地连接，库存服务事务由另一个进程管理，HTTP 响应和本地确认之间有可观察的持久化窗口。

```mermaid
sequenceDiagram
    participant T as Trade
    participant TD as Trade DB
    participant I as Inventory
    participant ID as Inventory DB
    T->>TD: 提交 RESERVING 和原命令
    T->>I: 发送原命令
    I->>ID: 提交预占、审计和回执
    I-->>T: 原回执
    T->>TD: 确认受测试约束拒绝，回滚
    Note over TD,ID: 订单待确认，库存已预占
    T->>I: 用原命令 ID 查询
    I-->>T: 读取原持久回执
    T->>TD: 提交确认，进入待支付
```

对照用例 `OrderCreationIT.outboxFailureRollsBackAllPreviouslyWrittenFacts` 拒绝单体的 Outbox 写入，订单、快照、券和库存事实一起回滚。`appendFailureRollsBackOrderAndCouponBeforeAnyHttp` 证明远程路径在最初的 Trade 命令提交失败时也没有发出 HTTP。三条证据分别覆盖本地回滚、发送前回滚和远端已提交后的本地回滚。

## 复杂度与可观察成本

按 Git 跟踪的 `src/main/java/**/*.java` 文件统计，v0.4 的 Trade/Inventory/Provider 为 69/0/9，Day34 为 80/3/9。Trade 的版本化 SQL 迁移为 18 和 21。该口径只统计源文件和迁移文件，不代表逻辑复杂度或维护成本的完整度量。

新增工作包括 V19 的库存命令、V20 的持久 trace、V21 的操作审计，库存 V1/V2 的回执与版本墓碑、派发租约、有限查询重试和各阶段确认。默认单体路径仍可启动。启用远程模式要求 Trade 旧库存为空，已有远程订单时关闭模式会被启动检查拒绝。历史生产数据的大批量接管尚待验收。

| 已有实测 | 执行范围 | 耗时 |
|---|---|---|
| Day28 本机 v0.4 | Trade134、Provider8 项 IT | 14:38 |
| Day34 本机 `eeee3d3` | Trade146、Inventory8、Provider8 项 IT | 18:01 |
| Day34 最终 CI `542c2a8` | 每轮 Trade146、Inventory8、Provider8 项 IT | 11:27 / 10:23 |

每行有自己的测试集合、机器和依赖启动成本，适合核对验证工作量。没有同硬件、同负载的单体与远程订单端到端基准，拆分后的吞吐增减仍需专项测量。Day34 本机 500 并发梯度的 360 次池超时、112 次成功预占及全量释放对账单独保留。托管 CI 的 125 次成功与 375 次库存不足来自另一环境。

## 网络中断时的取舍

客户端无法区分响应丢失与库存尚未提交时，订单保留 RESERVING。调用超时、熔断和隔离保护本进程资源，原命令仍在数据库等待核对。该状态会降低立即完成下单的可用性，减少在结果未知时确认可支付或盲目释放库存的风险。库存恢复后再按持久回执收敛。

CAP 讨论针对发生网络分区时线性一致性和请求可用性的取舍。数据库本地事务、命令幂等和异步恢复分别处理不同层面的约束。当前同机服务停启实验验证了特定故障窗口，跨主机分区、多副本读写与注册中心高可用仍需另外验证。

调用治理当前采用每次等待 2.5 秒、每 Trade 最多两个实际库存调用、最近四次中至少两次故障时熔断 5 秒，以及最多两次合格回执查询。被取消的调用线程退出后才释放隔离名额。远端在超时后仍可能提交。租约限制确认权，在途 HTTP、总读体期限和整体收敛期限各有自己的边界。

## 演示时按证据讲解

先展示同库 Outbox 失败如何回滚全部本地事实，再展示库存已提交但 Trade 确认失败，最后展示按原 ID 查询恢复。随后说明取消墓碑如何拒绝迟到预占，以及在 Nacos 重启期间页面如何保持预占中。管理员分时核对库存和支付回执，活跃租约和旧命令阻止提前重试，操作审计保留原 ID。

已验证的人工恢复是单笔订单核对和符合条件的原命令调度。终态差异交人工复核。券过期状态、扫描公平性、历史消息契约映射、中危依赖和旧测试清理告警继续随版本记录。工程里程碑和学习者本人复现分别留证。

相关入口见 [Day31](../progress/day-31.md)、[Day32](../progress/day-32.md)、[Day33](../progress/day-33.md)、[Day34](../progress/day-34.md)及 [Day35 运行说明](../runbooks/day35-review.md)。
