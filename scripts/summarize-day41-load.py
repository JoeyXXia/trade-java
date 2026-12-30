"""Render only recorded FlashSaleLoadIT measurements. No network or third-party dependencies."""
from pathlib import Path
import argparse,html,json

parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('--input',required=True,type=Path)
parser.add_argument('--output-dir',required=True,type=Path)
parser.add_argument('--source-label',default='来源以相邻验收日志核对')
args=parser.parse_args()
raw=json.loads(args.input.read_text('utf-8-sig'))
rounds=raw.get('rounds',[])
assert isinstance(rounds,list) and len({r['callers'] for r in rounds})==len(rounds),'Repeated/invalid rounds'
for row in rounds:
    assert row['callers'] in [100,200,500]
    assert row['accepted']+row['expectedRejected']+row['httpErrors']==row['callers']
    assert len(row['latencyMicrosSorted'])==row['callers']
    assert row['latencyMicrosSorted']==sorted(row['latencyMicrosSorted'])
    if 'acceptedLatencyMicrosSorted' in row:
        assert len(row['acceptedLatencyMicrosSorted'])==row['accepted']

def pct(n,d):return '—' if not d else f'{100*n/d:.2f}%'
def ms(value):return '—' if value is None else f'{value:.2f}'
headers=['并发客户端','HTTP受理202','预期429','系统/传输错误','受理率','库存确认订单','未成单释放','全请求成单率','受理后成单率','未决','全部P95(ms)','已受理P95(ms)','观察总耗时(ms)']
table=[]
for callers in [100,200,500]:
    row=next((r for r in rounds if r['callers']==callers),None)
    if row is None:table.append([str(callers),*['未测']*(len(headers)-1)]);continue
    table.append([str(callers),str(row['accepted']),str(row['expectedRejected']),str(row['httpErrors']),pct(row['accepted'],callers),
        str(row['confirmedOrders']),str(row['released']),pct(row['confirmedOrders'],callers),pct(row['confirmedOrders'],row['durableAttempts']),
        str(row['unresolved']),ms(row.get('allP95Ms')),ms(row.get('acceptedP95Ms')),ms(row.get('observationMs'))])
complete=len(rounds)==3 and all(r.get('assertionsPassed') is True for r in rounds)
parts=['# Day41 秒杀分档实测',f'来源：{args.source_label}。记录时间：{raw.get("recordedAt","未记录")}。',
       f'负载轮次状态：{"三档轮次断言通过；整套验收以日志为准" if complete else "未完整验收，缺失档位不补写"}。',
       '| '+' | '.join(headers)+' |','| '+' | '.join(['---']*len(headers))+' |']
parts+=['| '+' | '.join(row)+' |' for row in table]
parts+=['','统计口径：每档只对首次创建持久受理号发送一个同步放行的HTTP请求/客户端；202是意图已保存，不是Lua入场或订单。429按BUSY/QUEUE_FULL归类，5xx与传输未知单列。随后对原号提交收件信息，由真实Redis/MQ/Inventory与定时工作者推进；只有PENDING_PAYMENT才记库存确认订单。总请求成单率分母为全部客户端，受理后成单率分母为数据库持久受理数。',
        '延迟是同机回环HTTP首轮请求的客户端观测，包含JWT验签、账号SQL和成功/快速拒绝；已受理P95另列，不能将大量429的低延迟说成订单延迟。观察总耗时从突发放行至全部结果采样，含第二阶段串行提交收件信息，不是纯后台耗时或生产SLA。',
        f'本次配置：入口并发{raw.get("entryConcurrent","未记录")}，单活动未成单积压{raw.get("pendingPerActivity","未记录")}，活动额度/远程实物{raw.get("saleQuotaAndPhysicalStock","未记录")}，测试工作者扫描{raw.get("workerDelaysMs","未记录")}ms，观察截止{raw.get("completionDeadlineSeconds","未记录")}秒。不是默认8/128的生产容量验收；并发客户端数不等于服务端同时处理数。',
        f'环境：JDK {raw.get("java","未记录")}，{raw.get("os","未记录")}，JVM可用处理器{raw.get("processors","未记录")}，最大堆配置{raw.get("maxHeapBytes","未记录")}字节。三档在同一进程顺序运行、每档新活动/SKU；前档待付款订单仍保留。用户及签名令牌在测量前准备，真实JWT验证和账号SQL保留，未压测注册/登录/付款。',
        f'Tomcat运行配置：acceptCount={raw.get("tomcatAcceptCount","未记录")}，maxConnections={raw.get("tomcatMaxConnections","未记录")}，maxThreads={raw.get("tomcatMaxThreads","未记录")}。这些是运行中的配置读数，不是已使用资源或无损连接承诺。',
        '一致性：各轮原始JSON包含SQL活动占用、持有资格、远程reserved、Outbox/Inbox、释放和未决数；没有通过提高限额、清Redis或提前订单到期来排空负载轮次。进程内并发闸门不是全局RPS/分布式限流；SQL积压检查要求各写入实例部署本版及一致配置。',
        '结果仅覆盖当前同机小额度、短突发和受控测试配置，不证明持续吞吐、多节点HA、真实支付链或整站容量。历史库存压力池超时等限制单独保留。','[原始测量JSON](measurements.json)']
table_end=5+len(table)
text='\n\n'.join(parts[:3])+'\n\n'+'\n'.join(parts[3:table_end])+'\n\n'+'\n\n'.join(p for p in parts[table_end:] if p)
args.output_dir.mkdir(parents=True,exist_ok=True)
target=args.output_dir/'measurements.json'
if target.resolve()!=args.input.resolve():target.write_bytes(args.input.read_bytes())
(args.output_dir/'load-report.md').write_text(text+'\n','utf-8')
thead=''.join('<th>'+html.escape(x)+'</th>' for x in headers)
tbody=''.join('<tr>'+''.join('<td>'+html.escape(x)+'</td>' for x in row)+'</tr>' for row in table)
paragraphs=''.join('<p>'+html.escape(p)+'</p>' for p in parts if p and not p.startswith(('#','|','[')))
document='<!doctype html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width"><title>Day41 秒杀实测</title><style>body{max-width:1500px;margin:32px auto;padding:0 20px;color:#183044;font:15px/1.8 system-ui}h1{color:#145270}table{border-collapse:collapse;width:100%}th,td{border:1px solid #cfdae3;padding:10px;text-align:right}th{background:#eaf2f6}p{max-width:1100px}.scroll{overflow-x:auto}</style><h1>Day41 秒杀分档实测</h1><div class="scroll"><table><thead><tr>'+thead+'</tr></thead><tbody>'+tbody+'</tbody></table></div>'+paragraphs+'<p><a href="measurements.json">原始测量 JSON</a></p></html>'
(args.output_dir/'load-report.html').write_text(document,'utf-8')
print(f'{len(rounds)} measured rounds; assertions complete={complete}; report={args.output_dir}')
