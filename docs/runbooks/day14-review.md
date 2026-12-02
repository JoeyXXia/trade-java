# Day14：第二周复盘与失败后数据库演示

本日不改生产服务、DDL或前端。先阅读[第二周模型与规则](../architecture/week2-order-model.md)、[下单运行手册](day13-orders.md)，保留无关PDF工作。所有实验都在真实Testcontainers MySQL中，没有对开发库执行迁移或故障SQL。

根目录准备JDK21与Linux Docker，然后执行：

```powershell
. ./scripts/env.ps1
$env:MAVEN_USER_HOME=Join-Path (Get-Location) '.tools/maven-user'
./mvnw.cmd -B -ntp -Pintegration verify
# 定向重复T02/T04/Outbox故障
./mvnw.cmd -B -ntp -Pintegration '-Dit.test=OrderCreationIT' verify
```

在输出查找DAY14行。stock-before与stock-after-rejected必须完全一致：本例买家的订单、金额头/行、库存头/行、RESERVE流水、幂等映射、Outbox均0，券AVAILABLE仍1，两个SKU各physical=10/reserved=0/available=10/version=0。拒绝请求中第二SKU要11件，库存只有10；第一SKU处理过的写入也不得留下。

stock-after-successful-retry将失败请求B数量从11改为1：因失败没有保留绑定，同键在确定失败后可成功：订单1、金额头1/行2、库存头1/行2、RESERVE流水2、幂等映射1、Outbox1；券AVAILABLE=0、RESERVED=1，A库存reserved2、B库存reserved1，两者version=1。金额仍4000-500+1000=4500分。

outbox-before与outbox-after-rejected也必须完全一致。测试为新订单范围添加CHECK，故意让最后事件插入失败返回503，清除CHECK后检查前面订单/券/库存/金额/流水均已回滚；不能将它解释成“请求没有写到数据库”。CHECK限制只属于隔离schema，绝不能复制到开发/生产库。

每个订单用例还执行：价格与预占SKU/数量双向匹配；预占明细状态正确；Outbox事件ID/订单ID/应付/币种与SQL事实匹配，缺失JSON字段也须失败；库存余额等于有效明细之和；券发行数等于领取数。这些是跨表业务断言，不是替代物理FK或新增分布式事务。

若任何断言失败，保留真实日志并修正，不发布已完成标签。若核心创建/回滚与远程CI通过，按计划标记工程基线v0.2，标签指向实际通过CI的提交；标签不意味着个人学习已通过、v0.1已补签或支付已完成。不得移动/覆盖已有同名标签。真实结果和最终标签见[Day14报告](../progress/day-14.md)。
