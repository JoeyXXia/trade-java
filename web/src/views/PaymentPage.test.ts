import { expect, it, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { createMemoryHistory } from 'vue-router'
import { makeRouter } from '../router'
import { useSession } from '../stores/session'
import PaymentPage from './PaymentPage.vue'
it('retains pending after unknown payment outcome and refreshes authoritative paid state', async () => {
 const pinia = createPinia(); const session = useSession(pinia)
 session.user = { id: '1', loginName: 'buyer', role: 'BUYER' }
 const router = makeRouter(pinia, createMemoryHistory()); await router.push('/orders/41/payment')
 const pending = { orderId: '41', state: 'PENDING_PAYMENT', payableCents: '9007199254741993' }
 const api = vi.spyOn(session, 'api').mockResolvedValueOnce(pending).mockRejectedValueOnce(new Error('timeout')).mockResolvedValueOnce({ ...pending, state: 'PAID' })
 const wrapper = mount(PaymentPage, { global: { plugins: [pinia, router] } }); await flushPromises()
 expect(wrapper.text()).toContain('¥90071992547419.93')
 await wrapper.findAll('button')[1]!.trigger('click'); await flushPromises()
 expect(wrapper.text()).toContain('待支付'); expect(wrapper.text()).not.toContain('已支付')
 expect(api.mock.calls[1]![1]).toEqual({ method: 'POST' })
 await wrapper.findAll('button')[0]!.trigger('click'); await flushPromises()
 expect(wrapper.text()).toContain('已支付'); expect(wrapper.findAll('button')).toHaveLength(1); wrapper.unmount()
})

it.each(['CLOSING', 'CLOSED'])('disables payment for %s and shows authoritative state', async state => {
 const pinia = createPinia(); const session = useSession(pinia); session.user = { id: '1', loginName: 'buyer', role: 'BUYER' }
 const router = makeRouter(pinia, createMemoryHistory()); await router.push('/orders/41/payment')
 vi.spyOn(session, 'api').mockResolvedValue({ orderId: '41', state, payableCents: '4500' })
 const wrapper = mount(PaymentPage, { global: { plugins: [pinia, router] } }); await flushPromises()
 expect(wrapper.text()).toContain(state === 'CLOSING' ? '关闭确认中，预占仍保留' : '已关闭'); expect(wrapper.findAll('button').map(b => b.text())).not.toContain('模拟支付'); wrapper.unmount()
})
