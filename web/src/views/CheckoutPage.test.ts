import { beforeEach, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { createMemoryHistory } from 'vue-router'
import { makeRouter } from '../router'
import { useSession } from '../stores/session'
import { ApiError } from '../api'
import CheckoutPage from './CheckoutPage.vue'
beforeEach(() => sessionStorage.clear())
async function setup() { const pinia = createPinia(); const session = useSession(pinia); session.user = { id: '1', loginName: 'buyer', role: 'BUYER' }; const router = makeRouter(pinia, createMemoryHistory()); await router.push('/checkout?sku=2'); await router.isReady(); return { session, options: { global: { plugins: [pinia, router] } } } }
const result = { id: '41', state: 'PENDING_PAYMENT', price: { currency: 'CNY', payableCents: '9007199254741993' } }
it('accepts a reservation-pending receipt and clears the submitted intent', async () => {
  const { session, options } = await setup()
  vi.spyOn(session, 'api').mockResolvedValueOnce({ ...result, state: 'RESERVING' })
  const wrapper = mount(CheckoutPage, options)
  await wrapper.get('[aria-label="收件人"]').setValue('Buyer')
  await wrapper.get('[aria-label="收货地址"]').setValue('Address')
  await wrapper.get('form').trigger('submit'); await flushPromises()
  expect(wrapper.get('[role=status]').text()).toContain('库存预占中')
  expect(wrapper.get('[role=status]').text()).toContain('确认库存后可支付')
  expect(wrapper.get('[role=status]').text()).not.toContain('应付')
  expect(sessionStorage.getItem('cf.order.pending.1')).toBeNull()
  wrapper.unmount()
})
it('preserves exact request and key across an unknown response and component remount', async () => {
  const { session, options } = await setup(); const api = vi.spyOn(session, 'api').mockRejectedValueOnce(new ApiError(0, 'NETWORK_ERROR', 'network')).mockResolvedValueOnce(result)
  let wrapper = mount(CheckoutPage, options); await wrapper.get('[aria-label="收件人"]').setValue('Buyer'); await wrapper.get('[aria-label="收货地址"]').setValue('Address'); await wrapper.get('form').trigger('submit'); await flushPromises()
  const sent = api.mock.calls[0]![1]!; const firstKey = (sent.headers as Record<string, string>)['Idempotency-Key']; expect(firstKey).toBeTruthy(); expect(wrapper.get('fieldset').attributes('disabled')).toBeDefined(); expect(sessionStorage.getItem('cf.order.pending.1')).toBeTruthy()
  wrapper.unmount(); wrapper = mount(CheckoutPage, options); await flushPromises(); await wrapper.get('form').trigger('submit'); await flushPromises()
  expect(api.mock.calls[1]![1]!.body).toBe(sent.body); expect((api.mock.calls[1]![1]!.headers as Record<string, string>)['Idempotency-Key']).toBe(firstKey); expect(wrapper.text()).toContain('¥90071992547419.93'); expect(sessionStorage.getItem('cf.order.pending.1')).toBeNull(); wrapper.unmount()
})
it('allows editing after a definite business rollback and uses a new intent key', async () => {
  const { session, options } = await setup(); const api = vi.spyOn(session, 'api').mockRejectedValueOnce(new ApiError(409, 'INSUFFICIENT_STOCK', 'stock')).mockResolvedValueOnce(result)
  const wrapper = mount(CheckoutPage, options); await wrapper.get('[aria-label="收件人"]').setValue('Buyer'); await wrapper.get('[aria-label="收货地址"]').setValue('Address'); await wrapper.get('form').trigger('submit'); await flushPromises(); expect(sessionStorage.getItem('cf.order.pending.1')).toBeNull(); expect(wrapper.get('fieldset').attributes('disabled')).toBeUndefined()
  await wrapper.get('[aria-label="数量 1"]').setValue('2'); await wrapper.get('form').trigger('submit'); await flushPromises(); expect((api.mock.calls[0]![1]!.headers as Record<string, string>)['Idempotency-Key']).not.toBe((api.mock.calls[1]![1]!.headers as Record<string, string>)['Idempotency-Key']); wrapper.unmount()
})
it('blocks a corrupt pending request rather than silently generating a second key', async () => {
  const { session, options } = await setup(); sessionStorage.setItem('cf.order.pending.1', 'broken'); const api = vi.spyOn(session, 'api'); const wrapper = mount(CheckoutPage, options); await wrapper.get('form').trigger('submit'); await flushPromises(); expect(wrapper.text()).toContain('无法恢复'); expect(api).not.toHaveBeenCalled(); expect(sessionStorage.getItem('cf.order.pending.1')).toBe('broken'); wrapper.unmount()
})
it('does not display a prior buyer response after the account changes', async () => {
  const { session, options } = await setup(); let complete!: (v: unknown) => void; vi.spyOn(session, 'api').mockImplementationOnce(() => new Promise(resolve => { complete = resolve })); const wrapper = mount(CheckoutPage, options); await wrapper.get('[aria-label="收件人"]').setValue('Old buyer'); await wrapper.get('[aria-label="收货地址"]').setValue('Private address'); await wrapper.get('form').trigger('submit'); session.user = { id: '2', loginName: 'other', role: 'BUYER' }; await flushPromises(); complete(result); await flushPromises(); expect(wrapper.text()).not.toContain('订单 41'); expect((wrapper.get('[aria-label="收货地址"]').element as HTMLTextAreaElement).value).toBe(''); wrapper.unmount()
})
