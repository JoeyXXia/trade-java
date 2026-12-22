<script setup lang="ts">
import { ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ApiError, describe, jsonBody } from '../api'
import { money, quantity } from '../catalog'
import { orderStateLabels, pending, parseReceipt, type Receipt } from '../orders'
import { useSession } from '../stores/session'
const session = useSession(); const route = useRoute()
const items = ref([{ skuId: String(route.query.sku ?? ''), count: String(route.query.quantity ?? '1') }])
const receiver = ref(''); const address = ref(''); const coupon = ref(''); const error = ref(''); const busy = ref(false)
const attempt = ref<ReturnType<typeof pending> | null>(null); const receipt = ref<Receipt | null>(null)
const blocked = ref(false)
const storage = (owner: string) => `cf.order.pending.${owner}`
function restore() {
  attempt.value = null; receipt.value = null; blocked.value = false; error.value = ''; receiver.value = ''; address.value = ''; coupon.value = ''; items.value = [{ skuId: String(route.query.sku ?? ''), count: String(route.query.quantity ?? '1') }]
  const owner = session.user?.id; if (!owner) return
  try { const raw = sessionStorage.getItem(storage(owner)); if (raw) { const saved = pending(JSON.parse(raw)); attempt.value = saved; receiver.value = saved.body.receiver; address.value = saved.body.address; coupon.value = saved.body.pricing.couponClaimId ?? ''; items.value = saved.body.pricing.items.map(i => ({ skuId: i.skuId, count: String(i.quantity) })) } }
  catch { blocked.value = true; error.value = '无法恢复待确认请求，请保留当前页面并联系管理员核对订单。' }
}
watch(() => session.user?.id, restore, { immediate: true })
async function submit() {
  if (busy.value || receipt.value || blocked.value) return
  const owner = session.user?.id; if (!owner) return
  error.value = ''
  try {
    if (!attempt.value) {
      const created = pending({ key: crypto.randomUUID(), body: { receiver: receiver.value, address: address.value, pricing: { items: items.value.map(i => ({ skuId: i.skuId, quantity: quantity(i.count) })), couponClaimId: coupon.value || null } } })
      sessionStorage.setItem(storage(owner), JSON.stringify(created)); attempt.value = created
    }
  } catch { error.value = '请填写有效的收件人、地址、SKU和1–999件数量；SKU不能重复。'; return }
  const sent = attempt.value; busy.value = true
  try {
    const init = jsonBody(sent.body); const result = parseReceipt(await session.api('/api/orders', { ...init, headers: { ...init.headers, 'Idempotency-Key': sent.key } }))
    if (session.user?.id === owner) { receipt.value = result; attempt.value = null; sessionStorage.removeItem(storage(owner)) }
  } catch (reason) {
    if (session.user?.id !== owner) return
    error.value = describe(reason)
    if (reason instanceof ApiError && (reason.status === 400 || reason.status === 404 || (reason.status === 409 && reason.code !== 'IDEMPOTENCY_CONFLICT'))) { attempt.value = null; sessionStorage.removeItem(storage(owner)) }
  } finally { busy.value = false }
}
</script>
<template><section class="panel"><RouterLink to="/catalog">← 返回商品</RouterLink><h1>创建订单</h1>
  <p>固定运费10元，价格与优惠以提交时的服务器校验为准。</p>
  <p v-if="error" role="alert">{{ error }}</p>
  <div v-if="receipt" role="status">
    <template v-if="receipt.state === 'RESERVING'">订单 {{ receipt.id }} 已提交，库存预占中。确认库存后可支付。</template>
    <template v-else>订单 {{ receipt.id }} 已创建，{{ orderStateLabels[receipt.state] }}。应付 {{ money(receipt.payableCents) }}</template>
    <RouterLink :to="`/orders/${receipt.id}/payment`">查看订单状态</RouterLink>
  </div>
  <form v-else class="catalog-form" @submit.prevent="submit"><fieldset :disabled="busy || !!attempt">
    <div v-for="(item, index) in items" :key="index"><label>SKU <input v-model="item.skuId" :aria-label="`SKU ${index + 1}`" inputmode="numeric" required></label><label>数量 <input v-model="item.count" :aria-label="`数量 ${index + 1}`" inputmode="numeric" maxlength="3" required></label><button v-if="items.length > 1" type="button" @click="items.splice(index, 1)">移除</button></div>
    <button type="button" :disabled="items.length >= 50" @click="items.push({ skuId: '', count: '1' })">增加商品</button>
    <label>收件人 <input v-model="receiver" aria-label="收件人" maxlength="64" required></label>
    <label>收货地址 <textarea v-model="address" aria-label="收货地址" maxlength="500" required /></label>
    <label>已领取的券编号（可选） <input v-model="coupon" aria-label="券编号" inputmode="numeric"></label>
  </fieldset><p v-if="attempt">请求已保存；结果未确认时请重试原请求，避免重复下单。</p><button type="submit" :disabled="busy || blocked">{{ busy ? '提交中…' : attempt ? '重试原请求' : '提交订单' }}</button></form>
</section></template>
<style scoped>
fieldset { border: 0; padding: 0; min-width: 0; display: grid; gap: 16px; }
fieldset > div { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) auto; gap: 12px; align-items: end; }
input, textarea { box-sizing: border-box; width: 100%; }
[role=status], [role=alert] { overflow-wrap: anywhere; }
button { font: inherit; padding: 10px 14px; cursor: pointer; }
@media (max-width: 600px) { fieldset > div { grid-template-columns: minmax(0, 1fr); } }
</style>
