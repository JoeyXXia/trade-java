# Day21 第三周复盘与双演示

只复盘Day15–20，不推进Day22。先读week3-payment-refund-model.md，再沿PaymentStore→ProviderClient→PaymentSettlement/OrderClosure和RefundStore→RefundActions→ReturnReceipts走读。禁止用人工UPDATE订单/退款或手动加库存伪造演示。

## 本轮演示录制

本轮使用真实MySQL与独立provider JAR，复用既有断言，只增加DAY21去敏事实输出；不增加用例数量，不修改业务或测试预期。录制格式为asciicast v2终端文本，非浏览器视频。review.cast为本次实际stdout带时间录制；success.cast与failure.cast按对应测试范围切分，保留实际输出间隔。可用兼容asciicast v2播放器打开，也可阅读review.txt和facts.json。

根目录先按既有环境设置Java21/Maven Wrapper与Docker Linux，再运行：

```powershell
./mvnw.cmd -B -ntp -pl backend/trade-service -Pintegration '-Dit.test=RefundFlowIT#providerSuccessWithDiscardedHttpResponseRecoversByQuery,ReturnFlowIT#timelineShowsCommittedRefundAndReturnWithOwnerIsolation' verify
```

独立provider JAR须已通过根目录verify打包。业务源码未变，本地只定向执行两项相关真实IT，不重新宣称整套容器或前端已在本日运行；远程CI单独核对。夹具账户/密钥只用于临时容器，演示事实不含密码、token、地址或原始签名。

成功演示：付款→拣货/发货→全额退款确认→运营退货验收→本人时间线。应解释付款状态与退款状态独立、发货后退款不能立即恢复physical，最后验收只加实物一次。观察订单PAID、退款SUCCEEDED/RECEIVED、库存physical/reserved、唯一验收记录与事件。

失败演示：代理转发退款请求，等provider提交后丢弃HTTP响应；Trade收到异常且仍REQUESTED，预占保持。之后sweep查询同退款号恢复SUCCEEDED，provider账本数量不增加。失败窗口与恢复后各打印一份真实数据库事实，比较退款ID、远端数量、本地事件与余额。不能说“没收到响应就没有退款”，也不能换新退款号再退。

Day20浏览器截图/数据库是原日期证据，本日不声称重新录了浏览器。自动演示不是学习者亲自复现。

## 闭卷讲解与版本条件

- 独立画出CLOSING之前本地提交点、provider终态和Trade最终确认，任意插入一次EOF，判断是否允许释放。
- 指出新nonce与固定业务ID分别解决什么；说明签名正确但金额错误为何仍拒绝。
- 推演退款先受理/发货先完成、退货验收末尾写失败，写出physical/reserved与券状态。
- 解释TCP ACK、HTTP响应和数据库提交不是同一件事，说明当前超时与扫描实现的限制。

个人讲解、亲自负例复现仍待本人完成。按既有v0.2约定，v0.3仅作已验证工程复盘快照，不作为个人学习合格记录；需本地相关演示与远程检查真实通过后才创建，不移动旧标签、不补签v0.1。若远程或工程条件未满足，保留待办，不提前贴标签。
