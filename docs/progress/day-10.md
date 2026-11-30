# Day10：库存并发实验

日期：2026-11-30（上海），工作日自动任务。本轮仅Day10，开工本地与origin/main均为45a9058；Day9实现与必要验收已完成。原有.gitignore、docs/handbook/、scripts/build_handbook.py修改保留，不纳入提交。Day11缓存未开始，PDF由独立任务处理。

## 现状、最小方案与验收

现有InventoryReservations使用外层本地事务、固定父商品/SKU/库存锁序和条件更新；Day9仅验证小规模竞争。本轮不改生产代码、数据库迁移、连接池或依赖，复用真实Testcontainers MySQL与现有IT夹具。

两组改动：一是在InventoryReservationsIT增加参数化梯度与波次执行器；二是本报告、原始日志、环境证据和计划入口。涉及该测试文件、README、每日计划和docs/progress、docs/reports/day10；没有新服务或框架。

五项可观察验收条件：

1. 100/200/500个任务全部就绪后统一释放起跑屏障，Future有超时，执行器退出时关闭，无公共线程池隐式并发。
2. 每波两个正常SKU各有并发数四分之一件库存，一个额外SKU为0；20%请求包含零库存SKU，其余请求以正/逆序申请两个正常SKU。成功数不得超过容量；无池超时时必须恰好售完，有池超时时按实际成功数对账。拒绝按业务代码、池超时或异常/SQLState分类，不将数据库错误算成库存不足。
3. 拒绝请求没有预占头、行或流水；余额0≤reserved≤physical，available=physical-reserved，无部分预占。
4. 对成功订单再以同等并发数重复释放，轮转分配已成功订单，每单至少四次请求；单独统计RELEASED和池超时，所有已预占订单最终必须RELEASED，库存恢复可用，physical不变，每订单/SKU只记一次释放。
5. 预占与释放后都核对库存与有效明细之和、头/行状态、最新流水余额/版本、流水数量=version+1；所有测试结束再执行同样对账。

## 实验方法与边界

JDK21虚拟线程每任务一个，CountDownLatch分别实现就绪与起跑；每次调用在工作线程内创建TransactionTemplate事务，经注入Bean代理调用真实服务。没有用进程内CAS替代数据库原子性；AtomicLong只分配测试订单逻辑键。没有开放压测HTTP接口。

真实应用Hikari池上限8、获取连接超时3000ms保持不变。因此500是同时发起的客户端任务数，不是500条数据库连接或500个同时持锁事务。最易失败的边界是同步屏障、池等待/超时、锁等待/死锁与异步任务异常；异常不自动重试。库存不足属于预期业务拒绝，池超时作为基础设施失败单列，不冒充业务拒绝。测试允许记录池超时但要求成功不超容量、失败无遗留、所有成功订单最终释放；其他异常仍使测试失败。因此测试通过不代表请求零错误。

每梯度一次测量，没有单独预热、长时间稳态、HTTP链路或独立负载机；100/200/500不构成容量上限证明。elapsed包含线程启动/同步与事务完成，P50/P95从屏障释放后的各任务调用开始计时，包含连接获取、锁等待和提交。原始日志打印DAY10行，不填写未测的GC、精确池等待或QPS上限；完整性能诊断留后续计划。

## 复现与证据

根目录先`. ./scripts/env.ps1`设置JDK21，Docker Linux引擎就绪，再执行`./mvnw.cmd -B -ntp -Pintegration verify`。仅定向复现梯度可用`./mvnw.cmd -B -ntp -Pintegration '-Dit.test=InventoryReservationsIT#contentionGradientsReconcileCommittedFacts' verify`。

[backend.txt](../reports/day10/backend.txt)保留本轮完整命令输出。环境为[宿主CPU](../reports/day10/host-cpu.json)、[宿主内存](../reports/day10/host-memory.json)、[Docker分配](../reports/day10/docker.json)，版本/镜像摘要见日志；没有记录容器口令或令牌。最初普通权限CIM读取被拒，改为授权只读查询后成功，不将该工具权限失败记成业务失败。

## 首轮失败与修正

首轮500请求出现CannotCreateTransactionException，根因为HikariPool获取连接超过3000ms（日志实际等待3005ms，8个连接全部活跃，350个等待者）。原采集器只捕获DataAccessException，漏掉事务建立异常，Future收集提前退出后取消其他任务，导致后续Closed by interrupt与回滚异常。该连锁日志保留，不将中断引发的通信错误认作原始数据库故障。

修正只作用于实验采集器：收集每个RuntimeException，池超时明确分类POOL_TIMEOUT，其他根因按异常/SQLState记录为UNEXPECTED并断言拒绝。等待整波全部结束再对账，不增加连接数、放宽超时或重试来掩盖容量边界。释放波也分类，并逐订单断言所有成功订单最终已释放。

第二轮采集器完整记录500请求为112成功、29库存不足、359池超时，随后“成功数必须等于125容量”的假设失败。修正该实验假设：基础设施拒绝可能使库存未售完，要求成功数不超过容量，余额严格等于已提交成功数；无池超时仍要求售完。没有将359个超时改记成功，也没有改变生产配置。此前两轮失败日志分别保留为backend-initial.txt、backend-classification.txt。

## 最终梯度结果

以下只引用最终backend.txt这一轮，前两轮不合并挑选最优值。耗时单位ms，成功是事务提交成功；池超时不是库存不足。

| 请求数 | 容量 | 成功 | 库存不足 | 池超时 | 波次elapsed | 调用P50 | 调用P95 |
|---|---|---|---|---|---|---|---|
| 100 | 25 | 25 | 75 | 0 | 1768.782 | 1188.768 | 1678.075 |
| 200 | 50 | 50 | 150 | 0 | 3002.834 | 1997.579 | 2895.374 |
| 500 | 125 | 113 | 29 | 358 | 3221.557 | 3019.739 | 3027.387 |

三个梯度的释放分别100/200/500请求全部返回RELEASED，25/50/113个成功订单全部释放，库存余额、有效明细与流水对账通过。500请求波有71.6%池超时，说明现有本机环境与8连接/3秒配置无法无错误承接该突发；不能用库存安全断言通过宣称服务在500并发下可用性达标。未进行HTTP 5xx测量，因为此为内部服务事务实验。

最终完整命令于2026-11-30 15:09:07（上海）BUILD SUCCESS，46个真实容器IT及5个普通后端测试，0失败/错误/跳过。库存IT共14项通过（原11项加3个参数梯度）。前端无改动，本地本轮未重跑前端，不沿用旧结果冒充本次验证。人工学习复现与v0.1标签继续单列待办，不冒充学习者完成。

## GitHub交付与剩余限制

实验[2fca557](https://github.com/JoeyXXia/trade-java/commit/2fca557)与报告[c2c7f5c](https://github.com/JoeyXXia/trade-java/commit/c2c7f5c)正常推送main，无强推。[Actions 46371624006](https://github.com/JoeyXXia/trade-java/actions/runs/46371624006)绑定c2c7f5c78b8f71f4c6fc7ba35cce2b577c7487a3，checks及integration均success；两轮真实容器测试步骤于2026-11-30 15:14:56（上海）完成。前端测试/构建/审计门槛在checks实际通过。见[远程步骤证据](../reports/day10/github-actions.json)。此后仅补录CI文档，不把补录提交本身宣称为已经验收过的SHA。

Day10实验和必要正确性验收已完成。500请求的本机连接池失败率为真实已知限制，后续容量优化须有独立实验，不因CI成功覆盖本地结果。本轮未推进Day11、恢复或更改定时设置、改写PDF或创建标签。
