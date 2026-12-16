import assert from 'node:assert/strict'
import { test } from 'node:test'

function installBrowserMocks(handler) {
  const listeners = new Map()
  const calls = []
  globalThis.window = {
    location: { origin: 'http://localhost', pathname: '/accounts' },
    addEventListener(type, fn) { listeners.set(type, fn) },
    removeEventListener(type, fn) { if (listeners.get(type) === fn) listeners.delete(type) },
    dispatchEvent() { return true },
  }
  globalThis.CustomEvent = class CustomEvent { constructor(type) { this.type = type } }
  globalThis.document = { cookie: '' }
  globalThis.fetch = async (url, init = {}) => {
    calls.push({ url, init })
    return handler(url, init)
  }
  return calls
}

test('ledgerAccounts calls canonical endpoints with CSRF and never exposes credentials', async () => {
  const calls = installBrowserMocks(async (url, init) => {
    const body = url.endsWith('/auth/me')
      ? { id: 42, email: 'u@example.com' }
      : url.endsWith('/csrf')
        ? { headerName: 'X-CSRF-TOKEN', token: 'csrf-123' }
        : url.endsWith('/resolve')
          ? { resolutionDecisionId: 'res-1', resolvedConflictId: 'dec-1', operationId: 'op-1', status: 'CONFIRMED' }
          : { accountId: 'acc-1', mode: 'MANUAL' }
    return new Response(JSON.stringify(body), {
      status: 200,
      headers: { 'Content-Type': 'application/json', 'X-Session-User': '42' },
    })
  })

  const client = await import('../src/api/client.ts')
  await client.restoreBrowserSession()
  const mod = await import('../src/api/ledgerAccounts.ts')
  const created = await mod.createManualLedgerAccount()
  assert.equal(created.accountId, 'acc-1')

  const resolved = await mod.resolveLedgerConflict('acc-1', 'dec-1', {
    operationId: 'op-1',
    basis: 'Отчёт брокера',
  })
  assert.equal(resolved.status, 'CONFIRMED')

  const postCalls = calls.filter(c => (c.init.method ?? 'GET') === 'POST')
  assert.equal(postCalls.length, 2)
  assert.equal(postCalls[0].url, '/api/ledger-accounts')
  assert.equal(postCalls[0].init.headers['X-CSRF-TOKEN'], 'csrf-123')
  assert.equal(postCalls[1].url, '/api/ledger-accounts/acc-1/conflicts/dec-1/resolve')
  assert.equal(postCalls[1].init.headers['X-CSRF-TOKEN'], 'csrf-123')
  assert.ok(!postCalls.some(c => c.init.headers.Authorization))
})
