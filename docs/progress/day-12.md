# Day12：价格与优惠券

2026-12-01（上海），14:55任务。开工7fdc01c，本地与origin/main一致，Day11必要验收已完成；未发现已提交的Day12或可归属本日的在途改动。原.gitignore、docs/handbook、scripts/build_handbook.py修改保留。仅Day12，不提前实现Day13订单/Outbox/页面，不改PDF、标签或定时频率；原计划无依赖改动，后因CI严重漏洞门槛阻断，仅更新一个既有前端传递依赖，详见下文。

## 当前实现、方案与文件

已有目录当前锁定读与精确报价、库存预占、缓存及真实并发实验，尚无券、购物车计价或订单。沿用模块化单体、MySQL事实源、服务端金额、显式迁移和真实引擎验收约束。

三组可审查改动：V8四表及pricing类型/服务/控制器与统一错误；PricingIT真实HTTP、领取竞争、金额与回滚；本报告/日志/运行手册和README/计划入口。生产文件为db/migration/V8__pricing_coupons.sql、pricing/PricingTypes.java、PricingService.java、PricingController.java、identity/ApiErrors.java，无新服务或框架。

验收条件：

1. 活动总发行上限与(活动,用户)唯一约束，最后一张两买家竞争只一人成功，同买家并发重领为同一记录。
2. 创建仅ADMIN，领取和预览仅BUYER；主体来自认证，别人的券404，匿名401，客户端金额/主体额外字段400。
3. 单价从MySQL读取，固定运费1000分，满减仅按商品小计，一单至多一券；4000-500+1000=4500分。大于2^53金额精确往返，long溢出拒绝。
4. 券预占与快照同事务，MANDATORY拒绝无外层事务；第二个订单不能复用券，外层异常或明细写失败均不留下部分券/快照。
5. 同order同规范请求重试返回原快照，改内容冲突；RR旧快照后重试仍能读取已提交快照。每例结束核对发行数、预占绑定与快照明细小计。

最易失败边界是领取/预占锁序、同券竞争、旧RR快照、过期、跨买家访问以及总价/运费溢出。锁顺序和完整限制见[运行手册](../runbooks/day12-pricing-coupons.md)。

## 实际验证

[compile.txt](../reports/day12/compile.txt)为普通verify成功，保持默认无中间件启动。初次定向`./mvnw.cmd -B -ntp -Pintegration '-Dit.test=PricingIT' verify`于15:23:00（上海）BUILD SUCCESS：6项新IT与5项普通后端测试，无失败，见[pricing-initial.txt](../reports/day12/pricing-initial.txt)。

审查阶段修正潜在锁升级问题：预占直接排他锁买家，不先共享再升级；快照重试头/行改当前锁定读。另将计价和领取统一为活动→领取锁序，避免预览拿领取行、领取拿活动行的反序。移除本日未使用的creation_token字段，未通过扩大框架解决问题。上述是静态审查发现，未虚构成已发生事故。最终代码须重新完整验收，不把早期定向成功当作最终成功。

测试故障SQL只作用于隔离Testcontainers schema，不修改开发库。测试通过实际HTTP注册登录，可信内部预占则用真实事务代理；没有mock/H2替代。最终锁序代码完整回归于15:32:05（上海）BUILD SUCCESS，60项真实容器IT（计价9项、既有51项）及5项普通后端测试，0失败/错误/跳过，见[backend.txt](../reports/day12/backend.txt)。锁序审查前的8项计价版本回归也成功，保留[backend-before-lock-review.txt](../reports/day12/backend-before-lock-review.txt)。随后仅收紧对账SQL的NULL语义与买家一致性断言，最终9项计价IT与5项普通后端测试于15:40:17（上海）定向复验通过，见[pricing-verified.txt](../reports/day12/pricing-verified.txt)。本地后端未发生实际测试失败，审查修正与CHECK主动故障不冒充生产事故。主功能阶段前端未改动；后因CI审计最小补丁实际复验，见下文，不用旧结果代替本次。开发库未执行V8，全部迁移和故障发生在隔离schema。远程交付见最终交付段。

## 范围与未完成业务

今天只实现AVAILABLE与RESERVED，支付核销、关单释放、过期释放及退款规则尚未接入，不宣称完整券生命周期。order_id只是可信内部逻辑键，无真实订单表或买家预占接口。地址快照、库存/订单/券/Outbox联动与下单页是Day13/后续工作。本轮固定10元运费，不做配置平台、叠券或复杂计费策略。预览可变价且不占库存；实际创建仍须重校验。

没有填写QPS/P95等未测结果；Day10连接池限制、Day11有界陈旧、个人学习复现与v0.1待办原样保留。

本日只有一种满减规则与固定运费，直接在计价方法落实公式，没有提前引入策略注册器/促销框架。后续出现第二种确实需要的优惠规则时再提取策略；当前取舍是让权威金额、锁序和失败后数据库状态可审查，而不是增加抽象数量。优惠有效性在数据库校验语句时裁决，不承诺长事务提交或未来支付时仍未到期。

## 远程审计失败与最小修复

最终交付：安全修复[4799644](https://github.com/JoeyXXia/trade-java/commit/4799644)正常推送，[Actions 46601261095](https://github.com/JoeyXXia/trade-java/actions/runs/46601261095)绑定4799644c1adc850079968d88e6103f15e2e111ce，checks与integration均success，两轮真实容器步骤于2026-12-01 15:52:52（上海）完成。见[步骤证据](../reports/day12/github-actions.json)。本地65项后端、18项前端均验证；不把重复定向运行算作额外测试数量。之后仅补录CI文档，不把补录提交本身宣称为已验收的SHA。Day12工程与必要验收完成，Day13未开始；定时进度基线随证据更新，频率与PDF任务不变。

实现9e4457d、测试8e01ef0、报告9551433正常推送。首轮[Actions 46600334225](https://github.com/JoeyXXia/trade-java/actions/runs/46600334225)在npm审计失败，integration依赖跳过；后端普通测试、前端18项测试和生产构建均已通过，不能把跳过当作远程容器成功。见[失败摘录](../reports/day12/github-first-failure.txt)。

当次审计出现cross-spawn严重漏洞，先前仅4项中危的历史报告不能作为今天结论。[GitHub官方公告](https://github.com/advisories/GHSA-ghv9-86vm-4v8m)于12月1日收录，7.1.0包含修复；原锁定7.0.6受影响。没有运行攻击PoC或宣称项目已遭利用。

执行`npm update cross-spawn --package-lock-only --ignore-scripts`，仅web/package-lock.json的该包version/resolved/integrity三行更新为兼容范围内7.1.2，没有修改package.json、直接依赖或整套框架，也没有升级到最新8.x或降低审计门槛。记录见[npm-update.txt](../reports/day12/npm-update.txt)。重新npm ci、npm test、npm run build及npm audit --audit-level=high；复验前端6文件18项通过，类型检查/生产构建通过，同一审计门槛退出0；4项中危、0高危/严重，不宣称零漏洞。见[安装](../reports/day12/frontend-install.txt)、[前端测试](../reports/day12/frontend-tests.txt)、[构建](../reports/day12/frontend-build.txt)、[完整审计](../reports/day12/npm-audit.json)与[门槛输出](../reports/day12/npm-audit-gate.txt)。最终远程结果见本节的交付证据。
