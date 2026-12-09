# Day20：退货验收与时间线E2E（本地验收通过）

2026-12-09上海，基线3436bc9。Day19必要本地/远程验收已归档。本日只做退货验收、完整订单/物流/退款时间线及E2E，不做Day21复盘/MQ投递。原.gitignore与本地手册保留，历史PDF不动。

## 当前实现、方案与验收

已有退款SUCCEEDED及return_state=PENDING、库存SHIPPED和履约/物流唯一事件。三组最小改动：V14/ReturnReceipts/Controller与InventoryReservations.returned；Vue OrderTimeline/OrderDesk、角色入口和当前账号代次；ReturnFlowIT真实容器、组件测试、真实浏览器及本报告。无新业务框架或服务。

五项验收：重复并发验收仅恢复physical一次；退款未成功不可入库；买家不能调运营验收且时间线不能跨买家；末尾写失败全回滚；浏览器完成真实交易与退货闭环。主要边界是退款成功与验收顺序、重复物流事件、晚到旧账号响应、页面误将未知显示成功。

验收取买家→订单→履约→退款锁，仅已发货/签收且退款成功、待退货可恢复。库存SHIPPED→RETURNED，逐SKU恢复physical并检查long溢出，reserved不变，审计RETURN、return_receipt、退货状态RECEIVED和Outbox同事务。不同事件重复验收也无第二次实物增加；券仍USED，订单仍PAID。当前时间线在订单锁下读取已提交子状态，金额字符串，运营与买家分别校验；没有MQ可靠投递或生产物流承诺。

## 实际验证进展

普通verify通过compile.txt。前端最终27项组件测试与vue-tsc/Vite构建通过frontend-final.txt。容器首轮backend.txt失败在Ryuk连接，未进入退货用例；启动/检查现有Docker并重跑backend-retry.txt，未停用Ryuk、未使用H2或mock代替。浏览器夹具初次因ReturnFlowIT尚未编译失败，独立test-compile后重试；这些启动失败不计作业务通过。最终完整容器与真实浏览器结果待补录。

页面复用既有会话/刷新/权限路由，动作保存本页面eventId供未知后重试。账号或路由变化清空视图与动作键，晚到旧响应丢弃。运营可按订单号打开拣货/发货/退货入口；买家从下单支付进入时间线，可退款与签收。无分页订单列表，时间线事件按已有本地事件展示，不冒充消息消费。

## 失败诊断与最终本地结果

完整重跑backend-retry.txt实际仍BUILD FAILURE：Trade94项IT有1失败、4错误，其余89项通过；provider8项与普通后端7项通过。失败为既有InventoryReservationsIT的500请求释放后置断言：某个预占仍未RELEASED，伴随POOL_TIMEOUT。新增ReturnFlowIT4项错误在上下文启动前，root cause为provider测试库连接拒绝（Flyway无法连接localhost临时端口），没有进入退货业务断言。不将它们写成成功，也不凭并行夹具运行推断唯一根因。

浏览器夹具关闭后，以原参数串行 `-pl backend/trade-service -Pintegration '-Dit.test=ReturnFlowIT,InventoryReservationsIT' verify`，2026-12-09 16:27:22（上海）BUILD SUCCESS：库存14项（保留100/200/500梯度）与退货4项共18项，0失败/错误/跳过，见return-inventory-retry.txt。没有改连接池/放宽断言/停用Ryuk；原Day10本机连接池限制仍保留。仅复验先前失败的相关集合，未宣称另跑一遍全量成功。测试覆盖重复/并发物理恢复一次、退款未成功/买家拒绝、跨单eventId、末尾Outbox回滚全部SKU、时间线金额类型及对象隔离。

前端frontend-final.txt：9文件27项通过，vue-tsc/Vite构建通过。没有新增框架。浏览器采用CLI 0.1.24和真实Chrome、隔离MySQL、独立provider JAR及Trade；不是mock端到端。先前开发服务因根目录错误404，改显式web根目录5175；命令行.cmd对URL中&解析导致一次无效quantity命令，随后在页面数量框填写2，未绕过UI。夹具启动的首次自动审批超时未执行，重试成功；没有将超时解释为不安全拒绝。

## 真实浏览器与数据库证据

买家UI登录→两件SKU下单→应付3000分→真实模拟支付→运营UI登录拣货/发货CF_SIM_1→买家UI签收/全额退款→运营UI退货验收。最终页面显示订单PAID、DELIVERED、退款SUCCEEDED、退货RECEIVED及六条已落库事件。截图browser-returned.png、页面快照browser-final.yml、步骤browser-evidence.json和隔离库browser-db.json均归档本日reports。没有浏览器token注入或直接调用建单/发货API替代页面。

夹具退出前实际读取：orders=1、requests=1、outbox=6、return_receipt=1、physical=5、reserved=0，退款SUCCEEDED/RECEIVED；初始physical=5，买两件发货后为3，验收后恢复5。截图已目视检查中文与布局。临时数据库与provider随夹具关闭，未对开发库注入故障或新账号。脚本仅含合成fixture凭据，不是开发/生产账号。

这是一轮桌面浏览器实测，没有跨浏览器/移动端/长时间定时/生产容量证明。库存并发限制与本地环境失败保留，远程CI待提交后核验。Day21未开始；手册和历史PDF未改，本人学习清单仍独立。

## CI工具引导失败与修正

Actions48261374444绑定421cac8，checks失败、integration跳过；真实日志为wget无法获取锁定Maven3.9.11发行包，发生在Maven/测试启动前。见github-actions-initial.json，不能以此声称业务测试失败或通过。Day17出现过同阶段问题，本次为两个CI作业各增加独立Maven -v引导步骤，最多3次、间隔3秒；正式verify及两轮集成命令不重试、不放宽断言。保留Wrapper版本与校验配置、无新actions依赖。此修正只能处理可重试引导失败，持续网络失败仍退出非零。实际远程复验待新的提交运行，不凭YAML变更宣称通过。

## 远程验收完成

[Actions48262302977](https://github.com/JoeyXXia/trade-java/actions/runs/48262302977)绑定CI引导修正提交 `bd86f846969c8c5cf2540dbb6e46576defd160b7`，最终completed/success，更新时间2026-12-09 16:46:21（上海）。checks/integration均成功；引导步骤成功，实际日志两轮Trade94项IT、0失败/错误/跳过、均BUILD SUCCESS，耗时4分43秒、4分28秒。每轮ReturnFlowIT4项均通过。证据github-actions.json包含完整作业步骤和日志摘录。

checks同时通过27项前端测试/构建与既有high审计门槛、普通后端测试及Compose配置。门槛成功不等于零漏洞。连接器多次读取传输失败，公开API备用查询限流，停止重复请求；随后连接器恢复并交叉核验run、jobs与真实日志。没有使用查询错误推断CI失败，也没有重跑业务测试掩盖失败。

实现6e0b1a1、测试440e7ef、报告421cac8与CI引导修正bd86f84已交付。本地完整失败与原CI下载失败均保留，远程两轮成功不抹除本机连接池/环境限制。Day20工程、真实浏览器及必要本地/远程验收现已完成。此后补录文档提交不冒充本run已验证SHA。Day21未开始；人工学习复现仍独立，历史PDF/本地手册/其他项目不改。
