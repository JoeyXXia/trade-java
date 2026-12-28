<script setup lang="ts">
import { ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useSession } from '../stores/session'
import { describe } from '../api'
import { isOrderState, orderStateLabels } from '../orders'

type Result = { attemptId: string; state: string; orderId: string | null; orderState: string | null; failureCode: string | null }
const route = useRoute(); const session = useSession()
const result = ref<Result | null>(null); const error = ref(''); const busy = ref(false)
const labels: Record<string, string> = {
  PENDING_ADMISSION: '受理已保存，等待入场与提交收件信息', QUEUED: '已受理，排队处理中',
  PREPARED: '收件信息已保存，等待入场确认', RELEASING: '请求已停止，正在确认名额回补', RELEASED: '本次请求已结束，名额与资格已确认释放',
  WAITING_INVENTORY: '订单处理中，等待库存确认', ORDER_CREATED: '订单已创建，请查看订单状态',
  ORDER_FAILED: '订单未完成，请查看订单状态', REJECTED: '本次请求未能成单',
}
const reasons: Record<string, string> = {
  FLASH_SALE_QUOTA_EXHAUSTED: '活动名额已用完', FLASH_SALE_EPOCH_CHANGED: '活动已变更，请联系管理员核对原受理号',
  BUYER_UNAVAILABLE: '账号当前无法参与活动', PRODUCT_UNAVAILABLE: '商品当前不可用', CATALOG_NOT_SELLABLE: '商品已暂停销售',
}
let generation = 0
async function refresh() {
  const request = ++generation; const owner = session.user?.id; const id = String(route.params.id)
  result.value = null; error.value = ''; busy.value = true
  if (!owner) { busy.value = false; return }
  try {
    const value = await session.api(`/api/flash-sale-attempts/${id}/result`) as Result
    if (request !== generation || session.user?.id !== owner) return
    if (value.attemptId !== id || !Object.hasOwn(labels, value.state)
      || !(value.orderId === null || (typeof value.orderId === 'string' && /^[1-9]\d*$/.test(value.orderId)))
      || (['ORDER_CREATED', 'WAITING_INVENTORY', 'ORDER_FAILED'].includes(value.state) && !value.orderId)) throw new Error('结果暂未确认，请按原受理号刷新。')
    result.value = value
  } catch (reason) { if (request === generation && session.user?.id === owner) error.value = describe(reason) }
  finally { if (request === generation) busy.value = false }
}
watch(() => [route.params.id, session.user?.id], refresh, { immediate: true })
</script>
<template><section class="panel">
  <h1>活动受理结果</h1>
  <p>受理号 {{ route.params.id }}</p>
  <p>受理和入场后仍需异步处理，库存确认后才能支付。</p>
  <p v-if="error" role="alert">{{ error }}</p>
  <p v-if="result" role="status">{{ labels[result.state] }}</p>
  <p v-if="result?.failureCode">{{ reasons[result.failureCode] ?? '请求未能完成，请联系管理员核对原受理号' }}</p>
  <p v-if="result?.orderId">订单 {{ result.orderId }} · {{ isOrderState(result.orderState) ? orderStateLabels[result.orderState] : '状态待确认' }}</p>
  <RouterLink v-if="result?.orderId" :to="`/orders/${result.orderId}/payment`">查看订单状态</RouterLink>
  <button type="button" :disabled="busy" @click="refresh">{{ busy ? '查询中…' : '刷新原受理结果' }}</button>
</section></template>
