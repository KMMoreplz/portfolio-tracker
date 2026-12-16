import assert from 'node:assert/strict'
import { test } from 'node:test'

const draft = { depositId: 'draft', accountId: 'account', endpoint: 'https://broker.fixture.invalid:8443/credential-deposit', permit: 'fixture-permit', proof: 'fixture-proof' }
const token = 'synthetic-e52-browser'

async function api() {
  try { return await import('../src/api/brokerDeposit.ts') }
  catch (error) {
    if (error.code === 'ERR_MODULE_NOT_FOUND') assert.fail('Direct broker deposit capability is absent')
    throw error
  }
}

test('broker token is sent once as a body only to the dedicated TLS endpoint', async () => {
  const { submitBrokerDeposit } = await api()
  let calls = 0
  await submitBrokerDeposit(draft, token, undefined, (endpoint, request) => {
    calls++
    assert.equal(String(endpoint), draft.endpoint)
    assert.equal(request.credentials, 'omit')
    assert.equal(request.redirect, 'error')
    assert.equal(request.cache, 'no-store')
    assert.equal(request.referrerPolicy, 'no-referrer')
    assert.equal(request.headers.Authorization, 'Bearer ' + draft.permit)
    assert.equal(request.headers['X-Deposit-Session'], draft.proof)
    assert.equal(request.headers['Content-Type'], 'application/octet-stream')
    assert.equal(request.body, token)
    return Promise.resolve(new Response(null, { status: 204 }))
  })
  assert.equal(calls, 1)
})

test('insecure, credentialed, query and wrong-path URLs never receive a broker token', async () => {
  const { submitBrokerDeposit } = await api()
  for (const endpoint of ['http://broker.fixture.invalid/credential-deposit', 'https://x@broker.fixture.invalid/credential-deposit',
    draft.endpoint + '?token=x', 'https://broker.fixture.invalid/api/credential-deposit', draft.endpoint + '#fragment']) {
    await assert.rejects(submitBrokerDeposit({ ...draft, endpoint }, token, undefined, () => assert.fail('Unsafe endpoint was reached')),
      { message: 'Некорректный адрес защищённой передачи.' })
  }
})

test('failure exposes no upstream payload or secret, and does not retry', async () => {
  const { submitBrokerDeposit } = await api()
  let calls = 0
  await assert.rejects(submitBrokerDeposit(draft, token, undefined, async () => {
    calls++
    return new Response(token, {status: 503})
  }), { message: 'Передача токена не подтверждена.' })
  assert.equal(calls, 1)
})

test('a readable receiver rejection is distinguishable from a lost reply', async () => {
  const { submitBrokerDeposit } = await api()
  await assert.rejects(submitBrokerDeposit(draft, token, undefined, async () => new Response(null, {status: 403})),
    { kind: 'REJECTED' })
  await assert.rejects(submitBrokerDeposit(draft, token, undefined, async () => { throw new TypeError('fetch failed') }),
    { kind: 'UNCONFIRMED' })
})

test('the web application origin is never a credential receiver', async () => {
  const { submitBrokerDeposit } = await api()
  globalThis.location = new URL(draft.endpoint)
  try {
    await assert.rejects(submitBrokerDeposit(draft, token, undefined, () => assert.fail('same-origin send')),
      { kind: 'NOT_SENT' })
  } finally { delete globalThis.location }
})
