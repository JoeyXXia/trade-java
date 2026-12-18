<script setup lang="ts">
import { ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useSession } from '../stores/session'
import { describe, record } from '../api'
import { cents, money } from '../catalog'
import { isOrderState, orderStateLabels, parseReceipt, type OrderState } from '../orders'
const route = useRoute(); const session = useSession()
const state = ref<OrderState | ''>(''); const amount = ref(''); const error = ref(''); const busy = ref(false)
let generation = 0
async function load(action: 'status' | 'pay' | 'cancel' = 'status') {
  if (busy.value) return
  const ticket = generation; const owner = session.user?.id; const id = String(route.params.id)
  if (!owner || !/^[1-9][0-9]*$/.test(id)) return
  busy.value = true; error.value = ''
  try {
    const endpoint = action === 'cancel' ? 'inventory-cancel' : 'payment'
    const data = await session.api(`/api/orders/${id}/${endpoint}`, { method: action === 'status' ? 'GET' : 'POST' })
    if (ticket !== generation || owner !== session.user?.id) return
    if (action === 'cancel') {
      const receipt = parseReceipt(data)
      if (receipt.id !== id) throw new Error('无法识别订单状态')
      state.value = receipt.state; amount.value = receipt.payableCents
    } else {
      if (!record(data) || data.orderId !== id || !isOrderState(data.state)) throw new Error('无法识别支付状态')
      const value = cents(data.payableCents); state.value = data.state; amount.value = value
    }
  } catch (reason) { if (ticket === generation && owner === session.user?.id) error.value = `${describe(reason)}；结果未确认时请刷新或重试本订单。` }
  finally { if (ticket === generation) busy.value = false }
}
watch(() => [route.params.id, session.user?.id], () => { generation++; state.value = ''; amount.value = ''; error.value = ''; busy.value = false; void load() }, { immediate: true })
</script>
<template><section class="panel"><h1>订单支付</h1><RouterLink :to="`/orders/${route.params.id}/timeline`">订单时间线</RouterLink><p>订单 {{ route.params.id }}</p>
  <p v-if="amount">应付 {{ money(amount) }}</p><p role="status">{{ state ? orderStateLabels[state] : '状态待确认' }}</p>
  <p v-if="error" role="alert">{{ error }}</p>
  <button :disabled="busy" @click="load()">刷新状态</button>
  <button v-if="state === 'PENDING_PAYMENT'" :disabled="busy" @click="load('pay')">模拟支付</button>
  <button v-if="state === 'RESERVING'" :disabled="busy" @click="load('cancel')">取消预占</button>
  <p>此页面使用本地模拟支付提供方。</p></section></template>
