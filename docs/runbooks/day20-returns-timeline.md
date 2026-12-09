# Day20 退货验收与时间线

显式迁移Trade至V14，沿用database,payments及独立provider配置。应用不自动迁移/seed，开发库不用于故障注入。ADMIN/OPERATOR POST `/api/operations/orders/{id}/return-receipt`，正文eventId为小写UUID；仅已发货/签收、退款SUCCEEDED、return_state=PENDING可验收。成功后RECEIVED，库存RETURNED；重复验收不增加第二次physical，reserved保持原值。未成功退款409，买家调用403。

GET `/api/orders/{id}/timeline` 返回付款、履约、退款/退货状态和已落库事件。买家仅本人，其他买家404；运营可查订单处理履约。金额使用字符串，不返回其他用户或凭据。页面 `/orders/{id}/timeline`；买家可从支付页进入，导航“订单”可输入订单编号，运营入口可按编号打开同页处理拣货、发货、退货。没有分页订单搜索或真实物流接入。

页面未知结果不显示成功，刷新以服务器为准；物流动作保留本页面eventId供重试。重新加载后若使用新eventId，服务端按已完成状态/订单唯一验收记录幂等。账号或路由变化清空旧响应。退款默认不退券；退款成功与实物验收是两件独立事实，不能仅凭退款回调加库存。

真实容器测试为ReturnFlowIT：并发/重复恢复、未到账拒绝、角色/归属、跨单事件复用、末尾Outbox回滚和时间线。根目录 `./mvnw.cmd -B -ntp -Pintegration verify`；必须先有Docker Linux引擎。不要在资源繁忙时把连接池失败当跳过。

浏览器隔离夹具源码scripts/Day20BrowserHarness.java，依赖Trade测试类ReturnFlowIT及TestImages，需先完成根目录打包和test-compile。用锁定Maven dependency:build-classpath取得Trade test scope依赖，加上target/classes、target/test-classes，javac编译至.tools/day20/classes并从仓库根目录运行该main。设置commerceflow.root为仓库绝对路径。夹具启动真实临时MySQL、独立provider JAR、Trade8080，显式迁移并仅在临时库创建browser_admin/browser_buyer，合成密码browser-fixture-only-123。这些不是开发或生产账户。夹具写.tools/day20/ready.json后再操作，完成写.tools/day20/stop，退出前写browser-db.json并销毁临时容器。失败时保留日志，不使用开发库替代。

Vite须显式以web目录为根启动（本轮5175），代理Trade8080。CLI-first Playwright按页面快照引用操作，顺序为买家下单两件→支付→运营拣货发货→买家签收退款→运营退货验收。每次换账号必须页面退出/登录，不用浏览器直接改token或绕过API。浏览器后置数据库断言及截图见本日进度与报告；未归档成功前不宣称E2E通过。

再次运行夹具前，仅删除.tools/day20/stop和ready.json这两个临时标记，防止立即退出或误读旧就绪信息。不要删除归档报告或开发数据库。
