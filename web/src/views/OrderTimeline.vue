<script setup lang="ts">
import { ref, computed, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useSession } from '../stores/session'
import { describe, record } from '../api'
import { cents, money } from '../catalog'
const route = useRoute(); const session = useSession()
const data = ref<Record<string, unknown> | null>(null); const error = ref(''); const busy = ref(false)
let generation = 0; let keys: Record<string, string> = {}
const operator = computed(() => ['ADMIN', 'OPERATOR'].includes(session.user?.role ?? ''))
const fulfillment = computed(() => data.value && record(data.value.fulfillment) ? data.value.fulfillment : {})
const refund = computed(() => data.value && record(data.value.refund) ? data.value.refund : {})
const events = computed(() => data.value && Array.isArray(data.value.events) ? data.value.events.filter(record) : [])
const labels: Record<string, string> = { ORDER_CREATED: '订单创建', ORDER_PAID: '支付成功', ORDER_PICKED: '拣货完成', ORDER_SHIPPED: '已发货', ORDER_DELIVERED: '已签收', REFUND_SUCCEEDED: '退款成功', ORDER_RETURNED: '退货验收入库' }
async function act(action = '') {
 if (busy.value) return
 const ticket = generation; const owner = session.user?.id; const id = String(route.params.id)
 if (!owner || !/^[1-9][0-9]*$/.test(id)) { error.value = '订单编号无效'; return }
 busy.value = true; error.value = ''
 try {
  if (action) {
   const path = action === 'refund' || action === 'received' ? `/api/orders/${id}/${action}` : `/api/operations/orders/${id}/${action}`
   keys[action] ??= crypto.randomUUID()
   await session.api(path, { method: 'POST', ...(action === 'refund' ? {} : { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ eventId: keys[action] }) }) })
  }
  const result = await session.api(`/api/orders/${id}/timeline`)
  if (ticket !== generation || owner !== session.user?.id) return
  if (!record(result) || result.orderId !== id || !record(result.fulfillment) || !record(result.refund) || !Array.isArray(result.events)) throw new Error('无法读取订单时间线')
  cents(result.payableCents); data.value = result
 } catch (e) { if (ticket === generation && owner === session.user?.id) error.value = `${describe(e)}；结果未确认时请刷新或重试原操作。` }
 finally { if (ticket === generation) busy.value = false }
}
watch(() => [route.params.id, session.user?.id], () => { generation++; data.value = null; error.value = ''; busy.value = false; keys = {}; void act() }, { immediate: true })
</script>
<template><section class="panel"><h1>订单时间线</h1><p v-if="error" role="alert">{{ error }}</p><button :disabled="busy" @click="act()">刷新时间线</button>
 <div v-if="data"><p>订单 {{ data.orderId }} · {{ data.state }} · 应付 {{ money(String(data.payableCents)) }}</p>
 <p>物流 {{ fulfillment.state }} <span v-if="fulfillment.tracking_id">{{ fulfillment.tracking_id }}</span></p>
 <p>退款 {{ refund.state }} · 退货 {{ refund.return_state }}</p>
 <ol><li v-for="(event, index) in events" :key="index">{{ labels[String(event.event_type)] ?? event.event_type }} · {{ event.created_at }}</li></ol>
 <RouterLink v-if="!operator && data.state === 'PENDING_PAYMENT'" :to="`/orders/${data.orderId}/payment`">前往支付</RouterLink>
 <button v-if="!operator && data.state === 'PAID' && refund.state !== 'SUCCEEDED'" :disabled="busy" @click="act('refund')">{{ refund.state === 'REQUESTED' ? '重试原退款' : '申请全额退款' }}</button>
 <button v-if="!operator && fulfillment.state === 'SHIPPED'" :disabled="busy" @click="act('received')">确认签收</button>
 <button v-if="operator && data.state === 'PAID' && fulfillment.state === 'NOT_PICKED' && refund.state === 'NONE'" :disabled="busy" @click="act('pick')">确认拣货</button>
 <button v-if="operator && fulfillment.state === 'PICKED' && refund.state === 'NONE'" :disabled="busy" @click="act('ship')">模拟发货</button>
 <button v-if="operator && refund.state === 'SUCCEEDED' && refund.return_state === 'PENDING'" :disabled="busy" @click="act('return-receipt')">确认退货验收</button>
 </div><p>模拟物流；退款不退券。发货后退款须实际验收退货后才能恢复库存。</p>
</section></template>
