# Day13：幂等创建订单

2026-12-01（上海），15:55任务。实际开工d1a6465，Day12必要验收和远程CI已完成，本地远端一致；原.gitignore、docs/handbook、scripts/build_handbook.py修改保留。只做Day13，不做Day14复盘/标签、支付、消息relay或PDF。

## 现状、方案和验收

已有目录、库存预占、可选缓存、券及权威价格快照，但没有真实订单入口。复用单体/JDBC/本地事务、既有认证请求/Router/Pinia，不加框架或依赖。当前约束仍为服务端金额、MySQL事实源、显式迁移、不自动seed/清库与用户对象授权。

三组改动：V9订单/幂等/Outbox三表、orders服务/DTO/Controller及统一错误；orders.ts、CheckoutPage、商品入口与路由，4个前端竞争/重试测试；OrderCreationIT的5个真实HTTP/事务测试、浏览器实验、运行手册和本报告/证据。

可观察验收条件：

1. 同用户同键并发正/逆序同请求，只一单、一份券/库存预占及一条Outbox；201+200、相同订单ID。
2. 成功键改数量/地址等内容409；键按用户+操作隔离，不同买家同键可建不同订单。未知金额/主体字段400，缺键/短键400，匿名401，非BUYER403，别人订单404。
3. 第二SKU不足时，已经写入的订单、价格/券、首SKU库存、流水、幂等映射与事件全部回滚；券恢复AVAILABLE。确定失败无幂等记录，可重试。
4. 最后Outbox写失败也回滚前面全部事实；成功后改目录再重试返回原金额快照，不重复预占。
5. 网络结果未知保留原键与请求，刷新仍同键，重试返回原订单；成功清除草稿，损坏草稿阻止新请求，账号切换不显示旧响应。390px无横向溢出。

最可能失败边界是幂等查重竞态、事务代理/自调用、计价与库存用户锁升级、后段写入失败及HTTP响应丢失。技术解释和未实现范围见[运行手册](../runbooks/day13-orders.md)。

## 实际验证

初次普通编译因catalog与orders均有Create、静态通配导入重名而失败，见[compile.txt](../reports/day13/compile.txt)；改为明确导入，普通verify通过[compile-fixed.txt](../reports/day13/compile-fixed.txt)。没有把编译修正写成生产事故。

定向`./mvnw.cmd -B -ntp -Pintegration '-Dit.test=OrderCreationIT' verify`5项新IT及5项普通后端测试通过，见[order-initial.txt](../reports/day13/order-initial.txt)。随后补齐Outbox事件信封，再跑完整`./mvnw.cmd -B -ntp -Pintegration verify`，2026-12-01 16:26:46（上海）BUILD SUCCESS：65项真实容器IT、5项普通后端测试，0失败/错误/跳过，见[backend.txt](../reports/day13/backend.txt)。5个新IT不冒充全部70项都是新增。

CHECK故障只针对本例之后的新Outbox订单ID，制造503后验证券、库存、价格和订单均回滚，清除CHECK；第二SKU不足与同键正/逆序竞争也实际执行。每例核对每个订单都有同买家的幂等映射、价格与库存头和一条Outbox，库存reserved=有效预占明细总数；原价格/券对账继续执行。

前端初次22项和构建通过；为窄屏收紧新表单CSS后再跑最终22项、类型检查/构建和审计，最终7文件22项通过，生产构建通过，见[frontend-verified.txt](../reports/day13/frontend-verified.txt)、[frontend-build-verified.txt](../reports/day13/frontend-build-verified.txt)。[本次审计](../reports/day13/npm-audit.json)4项中危、0高危/严重，同一[npm门槛](../reports/day13/npm-audit-gate.txt)退出0，不宣称零漏洞。合计70项后端、22项前端，不重复计算复验。不把组件mock当作真实联调。

## 浏览器与清理

使用Playwright技能、当前Spring应用、隔离Testcontainers MySQL、真实Vite代理和独立浏览器会话。初始联调Java参数文件中文类路径无法解码，改相对ASCII类路径；首次Vite重复host参数误设根目录导致404，改回原npm run dev；临时夹具20分钟保护期曾退出，重新创建隔离库。CLI首次拦截脚本语法不正确时实际产生一笔普通成功订单，保留为独立意图1，不将它算作响应丢失场景。

第二笔独立意图真实收到后端201后故意abort响应：页面出现NETWORK_ERROR、请求已保存、表单锁定，键与实际发送键一致。完整刷新后仍同键、同内容；移除拦截并重试，显示原订单2、30元，草稿清除。真实结果见[browser-results.json](../reports/day13/browser-results.json)，不是伪造超时或只断网却宣称后端已提交。

已查看[桌面未知结果](../reports/day13/browser-pending.png)、[390px完整表单](../reports/day13/browser-mobile-pending.png)、[重放成功](../reports/day13/browser-replayed.png)。390×844时scrollWidth≤innerWidth。由于有普通意图1和丢失响应意图2，最后应是两单而不是一单；[数据库聚合对账](../reports/day13/browser-db.json)用于排除第三单及重复占库。

测试夹具显式创建仅隔离库存在的临时账号/商品/库存，不是应用默认seed；没有开发库V9迁移、真实账号改权或开发数据写入。本轮浏览器、Vite和临时Spring应用关闭，隔离MySQL生命周期结束；截图只含虚构收件资料，报告不提交令牌、密码、原始认证网络记录或本地工具目录。

## 范围限制

订单明细复用不可变价格快照行，不再复制金额。Outbox仅PENDING落库，无MQ发送/消费保证；订单仅PENDING_PAYMENT，无支付/关单/释放、列表、后台PII页或跨标签页购物车。失败请求全回滚不永久绑定键；只有成功键承诺冲突/重放，未知结果必须保持原请求。当前买家行排他锁会串行化同买家创建，不声称高吞吐。Day10池超时和Day11陈旧窗口继续保留，没有测量新的QPS/P95。

Day14未开始，个人学习验收和v0.1/v0.2标签不代签。

## GitHub交付

后端及事务测试[b97e939](https://github.com/JoeyXXia/trade-java/commit/b97e939)、下单页与前端测试[a1a59f4](https://github.com/JoeyXXia/trade-java/commit/a1a59f4)、报告[d1497cf](https://github.com/JoeyXXia/trade-java/commit/d1497cf)正常推送main，没有强推或空提交。

[Actions 46620976674](https://github.com/JoeyXXia/trade-java/actions/runs/46620976674)绑定d1497cfd72533e9f6d1e82e7495ad58c143691c4，checks和integration均success，两个真实容器回归循环于2026-12-01 17:58:37（上海）完成。前端22项、构建和审计门槛在checks实际通过。见[远程步骤证据](../reports/day13/github-actions.json)。查询期间连接器曾有临时传输错误，用只读公开API核对后，连接器恢复并再次确认成功；没有把查询错误记为测试失败，也未凭本地结果推断远程成功。

随后仅补录本节和CI证据，业务实现与已验证SHA一致，不把补录提交本身宣称为已验收过的SHA。Day13工程和必要验收完成，下次仍按真实进度重新核对，任务时间不变；没有改PDF或其他项目。
