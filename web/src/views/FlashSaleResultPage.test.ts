import { expect, it, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { createMemoryHistory } from 'vue-router'
import { makeRouter } from '../router'
import { useSession } from '../stores/session'
import FlashSaleResultPage from './FlashSaleResultPage.vue'

async function fixture() {
  const pinia = createPinia(); const session = useSession(pinia)
  session.user = { id: '1', loginName: 'buyer', role: 'BUYER' }
  const router = makeRouter(pinia, createMemoryHistory()); await router.push('/flash-sale-attempts/attempt-1/result')
  return { pinia, session, router }
}

it('keeps queueing and inventory confirmation distinct from a created order', async () => {
  const { pinia, session, router } = await fixture()
  const base = { attemptId: 'attempt-1', state: 'QUEUED', orderId: null, orderState: null, failureCode: null }
  const api = vi.spyOn(session, 'api').mockResolvedValueOnce(base)
    .mockResolvedValueOnce({ ...base, state: 'WAITING_INVENTORY', orderId: '41', orderState: 'RESERVING' })
    .mockResolvedValueOnce({ ...base, state: 'ORDER_CREATED', orderId: '41', orderState: 'PENDING_PAYMENT' })
  const wrapper = mount(FlashSaleResultPage, { global: { plugins: [pinia, router] } }); await flushPromises()
  expect(wrapper.get('[role=status]').text()).toBe('已受理，排队处理中')
  expect(wrapper.find('a').exists()).toBe(false)
  await wrapper.get('button').trigger('click'); await flushPromises()
  expect(wrapper.get('[role=status]').text()).toBe('订单处理中，等待库存确认')
  await wrapper.get('button').trigger('click'); await flushPromises()
  expect(wrapper.get('[role=status]').text()).toBe('订单已创建，请查看订单状态')
  expect(api.mock.calls.map(call => call[0])).toEqual(Array(3).fill('/api/flash-sale-attempts/attempt-1/result'))
  wrapper.unmount()
})

it('reports unknown queries without retaining an earlier success', async () => {
  const { pinia, session, router } = await fixture()
  vi.spyOn(session, 'api').mockResolvedValueOnce({ attemptId: 'attempt-1', state: 'ORDER_CREATED', orderId: '41', orderState: 'PENDING_PAYMENT', failureCode: null })
    .mockRejectedValueOnce(new Error('timeout'))
  const wrapper = mount(FlashSaleResultPage, { global: { plugins: [pinia, router] } }); await flushPromises()
  await wrapper.get('button').trigger('click'); await flushPromises()
  expect(wrapper.find('[role=status]').exists()).toBe(false)
  expect(wrapper.find('a').exists()).toBe(false)
  expect(wrapper.find('[role=alert]').exists()).toBe(true)
  wrapper.unmount()
})

it('drops an old account response and rejects unknown result states', async () => {
  const { pinia, session, router } = await fixture()
  let finish!: (value: unknown) => void
  vi.spyOn(session, 'api').mockReturnValueOnce(new Promise(resolve => { finish = resolve }))
    .mockResolvedValueOnce({ attemptId: 'attempt-1', state: 'UNSUPPORTED', orderId: null })
  const wrapper = mount(FlashSaleResultPage, { global: { plugins: [pinia, router] } }); await flushPromises()
  session.user = { id: '2', loginName: 'other', role: 'BUYER' }; await flushPromises()
  finish({ attemptId: 'attempt-1', state: 'ORDER_CREATED', orderId: '41' }); await flushPromises()
  expect(wrapper.find('[role=status]').exists()).toBe(false)
  expect(wrapper.find('a').exists()).toBe(false)
  wrapper.unmount()
})

it('does not show qualification as released until the persisted return is confirmed', async () => {
  const { pinia, session, router } = await fixture()
  const base = { attemptId: 'attempt-1', state: 'PREPARED', orderId: null, orderState: null, failureCode: null }
  vi.spyOn(session, 'api').mockResolvedValueOnce(base)
    .mockResolvedValueOnce({ ...base, state: 'RELEASING' }).mockResolvedValueOnce({ ...base, state: 'RELEASED' })
  const wrapper = mount(FlashSaleResultPage, { global: { plugins: [pinia, router] } }); await flushPromises()
  expect(wrapper.get('[role=status]').text()).toBe('收件信息已保存，等待入场确认')
  await wrapper.get('button').trigger('click'); await flushPromises()
  expect(wrapper.get('[role=status]').text()).toBe('请求已停止，正在确认名额回补')
  expect(wrapper.text()).not.toContain('资格已确认释放')
  await wrapper.get('button').trigger('click'); await flushPromises()
  expect(wrapper.get('[role=status]').text()).toBe('本次请求已结束，名额与资格已确认释放')
  expect(wrapper.find('a').exists()).toBe(false); wrapper.unmount()
})
