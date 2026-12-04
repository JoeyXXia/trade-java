import { record } from './api'
import { cents } from './catalog'
export interface Checkout { pricing: { items: { skuId: string; quantity: number }[]; couponClaimId: string | null }; receiver: string; address: string }
export interface Receipt { id: string; payableCents: string; state: string }
export function parseReceipt(value: unknown): Receipt {
  if (!record(value) || !record(value.price) || value.price.currency !== 'CNY' || !['PENDING_PAYMENT', 'CLOSING', 'CLOSED', 'PAID'].includes(String(value.state))) throw new Error('Invalid order')
  return { id: cents(value.id), payableCents: cents(value.price.payableCents), state: String(value.state) }
}
export function pending(value: unknown): { key: string; body: Checkout } {
  if (!record(value) || typeof value.key !== 'string' || !/^[A-Za-z0-9_-]{8,128}$/.test(value.key) || !record(value.body)) throw new Error('Invalid pending order')
  const b = value.body
  if (typeof b.receiver !== 'string' || !b.receiver.trim() || b.receiver.length > 64 || typeof b.address !== 'string' || !b.address.trim() || b.address.length > 500 || !record(b.pricing) || !Array.isArray(b.pricing.items) || b.pricing.items.length < 1 || b.pricing.items.length > 50) throw new Error('Invalid checkout')
  const items = b.pricing.items.map(i => { if (!record(i) || typeof i.quantity !== 'number' || !Number.isInteger(i.quantity) || i.quantity < 1 || i.quantity > 999) throw new Error('Invalid quantity'); return { skuId: cents(i.skuId), quantity: i.quantity } })
  if (new Set(items.map(i => i.skuId)).size !== items.length) throw new Error('Duplicate SKU')
  return { key: value.key, body: { receiver: b.receiver.trim(), address: b.address.trim(), pricing: { items, couponClaimId: b.pricing.couponClaimId === null ? null : cents(b.pricing.couponClaimId) } } }
}
