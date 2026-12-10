# 第三周：支付、关闭、退款与退货的事实边界

复盘基线4477a9e，范围Day15–20；本轮不改业务、不接入MQ或拆服务。金额CNY分long、接口字符串；Trade与provider独立数据源，跨进程只走已签名HTTP。图示以当前代码为准，不代表学习者已亲自复现。

## 支付与关闭：同一个外部意图，两种本地推进者

```mermaid
sequenceDiagram
    participant B as 买家/扫描任务
    participant T as Trade本地事务
    participant P as 独立provider
    B->>T: prepare付款 / begin关闭
    T->>T: 用户→订单锁，持久固定意图
    Note over T: prepare或CLOSING提交，释放SQL事务
    B->>P: PUT意图/pay 或 POST close
    P->>P: 锁意图，OPEN到PAID或CLOSED
    Note over P: 不可逆终态；先close保留墓碑
    P-->>B: 可能成功，也可能响应丢失
    B->>P: 同ID查询，关闭路径close后GET
    alt PAID且凭据验签/金额有效
        B->>T: PaymentEvents → PaymentSettlement
        T->>T: 唯一流水+条件PAID+券USED+Outbox同事务
    else 确认CLOSED
        B->>T: ClosureStore.finish
        T->>T: 释放券/预占+条件CLOSED同事务
    else 未知/异常
        Note over T: 保留CLOSING和资源，后续重试
    end
```

对应源码：payments/PaymentStore、PaymentActions、OrderClosure、ClosureStore、PaymentEvents、PaymentSettlement；独立模块ProviderIntents。买家主动付款仅允许PENDING_PAYMENT；合法支付凭据可从PENDING_PAYMENT或CLOSING确认PAID。不能因本地CLOSING就拒绝远端已付事实，也不能因为HTTP失败就释放。关闭先于创建时，固定ID墓碑阻止迟到创建重新付款。

Provider意图OPEN/PAID/CLOSED和Trade订单PENDING_PAYMENT/CLOSING/PAID/CLOSED是不同状态机。关闭裁判在provider的单库锁事务，Trade依据确认结果完成本地业务；没有跨服务ACID。若本地最后Outbox失败，外部已付/已关不会回滚，下一次必须查询原业务ID恢复。

## 退款与实物恢复：两次确认不能压成一个status

```mermaid
flowchart TD
    A[订单PAID] --> B[本地固定退款号 REQUESTED提交]
    B --> C[事务外GET原退款号，404才PUT全额退款]
    C --> D{签名与付款/金额/币种匹配?}
    D -->|否或未知| B
    D -->|成功| E[退款SUCCEEDED和Outbox]
    E --> F{申请时已发货?}
    F -->|否| G[同事务释放reserved，不增加physical]
    F -->|是| H[return_state PENDING，暂不恢复实物]
    H --> I[运营实际验收且退款SUCCEEDED]
    I --> J[physical恢复一次，reserved不变]
    J --> K[唯一return_receipt + RECEIVED + RETURN审计/Outbox同事务]
```

订单仍PAID，代表支付历史；退款SUCCEEDED代表款项已退；履约SHIPPED/DELIVERED保留物流历史；return_state=RECEIVED与库存RETURNED表示实物确认。退款默认不退券，券仍USED。发货前成功退款库存RELEASED；发货后实物验收库存RETURNED，不能混用release。

退款/发货共享买家→订单锁：退款先写REQUESTED会阻止后续发货；发货先提交，则退款记录PENDING退货分支。ReturnReceipts在该锁下检查履约、退款，InventoryReservations.returned按SKU顺序锁库存，条件增加physical并检查long溢出/版本；验收记录和Outbox失败会整体回滚。唯一订单验收记录与状态前置检查使新eventId重复请求也不再加库存。

## 请求重复、签名重放和业务重放

| 层次 | 当前保护 | 不能证明的事 |
| HTTP请求 | request-v1绑定方法/路径/正文摘要/时间/nonce；新调用用新nonce | 不能证明远端业务未执行 |
| 提供方支付 | 固定意图、订单唯一、原子终态、原始凭据TEXT | 不是生产银行支付协议 |
| 提供方退款 | 固定退款号、付款/意图唯一全额退款 | 不支持部分退款或多次退款 |
| Trade成功确认 | 验签后再校验权威付款金额、唯一event/payment、原payload hash | 合法签名本身不等于业务合法 |
| 物流/退货 | UUID事件、每单阶段/验收唯一、条件库存变化 | 未证明多订单无死锁或高吞吐 |

TCP ACK只说明传输层接收字节，不能说明数据库提交。连接失败、请求超时或EOF可能发生在远端提交之后；HTTP调用返回失败是调用方观察结果，不是远端事务回滚通知。重复业务动作要靠业务ID与持久唯一键，不能靠TCP连接或短期缓存去重。JDK HttpClient配置连接2秒、请求5秒，但当前流式正文readNBytes没有独立实测的全程读截止保证；本轮响应丢失实验不等于慢流超时实验。

## 明确保留的限制

1. 单密钥HMAC、±60秒窗口、无轮换，仅本地模拟；不能声称生产支付安全认证。
2. 关闭与退款扫描每60秒最多50条，顺序处理、无退避/公平游标/死信，长期失败可能压住后续。
3. 关闭释放过期券时当前落回AVAILABLE；PricingService仍查campaign有效期拒绝使用，EXPIRED独立状态尚未实现。状态语义与总计划有差距，不能说已过期券恢复可用。
4. Outbox是本地落库，尚无relay/Inbox；部分履约事件统一aggregate版本字段不齐，消息接入前须审查事件契约，不把schema_version=1等同契约完善。
5. Day10/20本机500请求存在连接池超时或释放未完成失败；后续串行复验/CI通过不抹掉该容量限制。
6. 已有一轮真实浏览器交易/退货证据，不是多浏览器、移动端、生产负载或故障全覆盖。v0.1学习认证未补做，个人讲解与复现单独保留。
