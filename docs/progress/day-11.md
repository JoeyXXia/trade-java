# Day11：商品缓存

日期2026-11-30（上海），15:55工作日任务。实际开工98dbe1e，Day10代码、报告和远程CI已验收，本地与origin/main一致。只推进Day11；原.gitignore、docs/handbook、scripts/build_handbook.py保留，PDF不动，无Day12业务。

## 当前实现与最小方案

已有目录与精确报价、库存预占和并发实验；商品读取原本全从MySQL返回。按总计划前四周模块化单体、MySQL事实源、显式迁移、不自动seed/清库，复用已有Lettuce锁定版本。仅详情使用缓存，不改列表、管理读取、报价或库存逻辑。

三组改动：

1. CatalogCache/CatalogReads、Controller读入口与可选catalog-cache profile；既有Lettuce依赖从test提升，缓存30–40秒随机TTL与3秒空值TTL，64固定锁条带。
2. V7 catalog_cache_repair表、目录写同事务入任务、afterCommit失效、5秒补偿及代次Lua回填防护；不引入MQ或服务拆分。
3. CatalogCacheIT真实MySQL/Redis故障和竞态实验、运行手册、此报告与原始日志，必要README/计划入口。

验收条件：缓存命中与TTL可观察；回滚不失效不留任务；Redis故障详情回源、持久任务恢复后清理；迟到旧读不能重新污染新代次，慢回源不重启TTL；即使显示旧缓存价格，报价仍为数据库新价。最可能失败边界是提交与删除间崩溃、连接/命令超时、补偿重放、旧值回填与错误缓存JSON。

## 真实验证与失败

默认profile `./mvnw.cmd -B -ntp verify`已成功，普通HTTP检查不连接Redis，见[compile.txt](../reports/day11/compile.txt)。初次缓存定向测试编译失败，原因是测试通配导入使JUnit注解Container与Testcontainers接口Container重名；改为明确导入。首轮日志[cache-initial.txt](../reports/day11/cache-initial.txt)保留。

定向`./mvnw.cmd -B -ntp -Pintegration '-Dit.test=CatalogCacheIT' verify`于16:06:19（上海）BUILD SUCCESS，5项缓存IT与5项普通后端测试通过，见[cache-retry.txt](../reports/day11/cache-retry.txt)。之后限制Lettuce队列为128并拒绝断连排队、设置250ms连接超时，再跑完整回归；于2026-11-30 16:10:25（上海）BUILD SUCCESS，51项真实容器IT（原46项加缓存5项）及5项普通后端测试，0失败/错误/跳过，见[backend.txt](../reports/day11/backend.txt)。前端无改动，本地未重跑前端，不挪用旧结果。开发库未执行V7；本轮迁移均为隔离Testcontainers schema。测试直接调用真实Spring代理与事务、真实MySQL和鉴权Redis，不使用缓存mock。测试认证上下文是隔离ADMIN夹具，不声称本日重新验收JWT登录HTTP链路。

## 边界

运行方式、失效时序、key协议、已实现与未实现保证见[运行手册](../runbooks/day11-catalog-cache.md)。正值陈旧至多原始加载前起40秒、空值3秒；旧在途响应允许返回，代次只防止它再污染缓存。补偿扫描5秒不是固定恢复承诺，积压会延长。报价访问权威DB，未实现订单结算。

Day10本机500请求出现连接池超时的限制仍保留，未因加入缓存宣称已修复。缓存长期故障回源可能增加数据库压力；没有新吞吐量、命中率、P95或高并发改进数据。没有填学习者个人复现或v0.1标签完成。

## GitHub交付

实现[c6517ce](https://github.com/JoeyXXia/trade-java/commit/c6517ce)、测试[9464453](https://github.com/JoeyXXia/trade-java/commit/9464453)、报告[264dc34](https://github.com/JoeyXXia/trade-java/commit/264dc34)正常推送main，无强推。[Actions 46379663247](https://github.com/JoeyXXia/trade-java/actions/runs/46379663247)绑定264dc34a6c4097ba40aeee707f30e07b41dcca76，checks与integration均success，两轮真实容器步骤于2026-11-30 16:17:47（上海）完成。前端测试、构建、审计门槛在checks实际通过。见[远程证据](../reports/day11/github-actions.json)。随后仅补录CI文档，不把补录提交本身宣称为已验收SHA。

Day11工程与必要验收完成，定时任务基线随证据更新，下次重新核对后选择最早未完成Day；本轮未实现Day12。任务时间不变，PDF独立任务与原有未提交工作保持原样。
