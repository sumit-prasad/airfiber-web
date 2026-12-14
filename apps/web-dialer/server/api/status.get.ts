import { networkInterfaces } from 'node:os'
import { defineHandler } from 'nitro/h3'
import { tabTokenHeader } from '@airfiber/protocol'
import { dialer } from '../lib/gateway-client'

export default defineHandler(async (event) => {
  event.res.headers.set('Cache-Control', 'no-store')
  try {
    const status = await dialer.statusFor(event.req.headers.get(tabTokenHeader))
    return { ...status, addresses: dialerAddresses() }
  } catch (error) {
    return new Response((error as Error).message || 'SIP gateway unavailable', { status: 503 })
  }
})

function dialerAddresses(): string[] {
  const found = new Set<string>()
  const published = process.env.PUBLIC_IP?.trim()
  if (published) found.add(published)
  for (const addrs of Object.values(networkInterfaces())) {
    for (const addr of addrs ?? []) {
      if (addr.internal) continue
      const family = String(addr.family)
      if (family !== 'IPv4' && family !== '4') continue
      if (isHomeLan(addr.address)) found.add(addr.address)
    }
  }
  return [...found]
}

function isHomeLan(ip: string): boolean {
  const parts = ip.split('.').map(Number)
  if (parts.length !== 4 || parts.some((value) => Number.isNaN(value))) return false
  const [a, b] = parts
  return a === 10 || (a === 192 && b === 168)
}
