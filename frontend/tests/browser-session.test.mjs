import assert from 'node:assert/strict'
import { test } from 'node:test'

const sessionUser = 'X-Session-User'
const firstId = '9007199254740993'
const otherId = '9007199254740994'
const csrf = { headerName: 'X-CSRF-TOKEN', token: 'fixture-only-csrf' }

const json = (body, id, status = 200) => Response.json(body, { status, headers: id ? { [sessionUser]: id } : {} })
const empty = (id) => new Response(null, { status: 204, headers: { [sessionUser]: id } })

async function tab(id, fetch) {
  const client = await import(`../src/api/client.ts?fixture=${id}`)
  const calls = []
  const events = []
  globalThis.window = { dispatchEvent: event => events.push(event.type) }
  globalThis.fetch = async (path, init) => {
    calls.push(`${init.method} ${path}`)
    return fetch(path, init)
  }
  assert.equal(typeof client.restoreBrowserSession, 'function', 'establish a tab-bound session explicitly')
  return { ...client, calls, events }
}

test('current tab shares one session CSRF token across ordinary mutations', async () => {
  const client = await tab('current', (path, init) => {
    if (path === '/api/auth/csrf') return json(csrf, firstId)
    assert.equal(init.headers['X-CSRF-TOKEN'], csrf.token)
    assert.equal(Object.keys(init.headers).includes(sessionUser), false)
    return json({ id: 1 }, firstId, 201)
  })
  assert.equal(await client.restoreBrowserSession(), true)
  await client.request('/portfolios', { body: { name: 'one' } })
  await client.request('/portfolios', { body: { name: 'two' } })
  assert.deepEqual(client.calls, ['GET /api/auth/csrf', 'POST /api/portfolios', 'POST /api/portfolios'])
  assert.deepEqual(client.events, [])
})

test('read from a changed account is not delivered and clears the local binding', async () => {
  const client = await tab('read', path => path === '/api/auth/csrf'
    ? json(csrf, firstId) : json([{ name: 'different account' }], otherId))
  await client.restoreBrowserSession()
  await assert.rejects(client.request('/portfolios'), { status: 401 })
  await assert.rejects(client.request('/portfolios', { body: { name: 'never sent' } }), { status: 401 })
  assert.deepEqual(client.calls, ['GET /api/auth/csrf', 'GET /api/portfolios'])
  assert.deepEqual(client.events, [client.UNAUTHORIZED_EVENT])
})

test('CSRF refusal invalidates the tab without refreshing or retrying the intent', async () => {
  const client = await tab('refusal', (path, init) => {
    if (path === '/api/auth/csrf') return json(csrf, firstId)
    assert.equal(init.headers['X-CSRF-TOKEN'], csrf.token)
    return json({ error: 'CSRF' }, null, 403)
  })
  await client.restoreBrowserSession()
  await assert.rejects(client.request('/portfolios', { body: { name: 'refused' } }), { status: 403 })
  await assert.rejects(client.request('/portfolios', { body: { name: 'not retried' } }), { status: 401 })
  assert.deepEqual(client.calls, ['GET /api/auth/csrf', 'POST /api/portfolios'])
  assert.deepEqual(client.events, [client.UNAUTHORIZED_EVENT])
})

test('explicit login does not adopt a different account during the post-login read', async () => {
  let signedIn = false
  const client = await tab('login-race', path => {
    if (path === '/api/auth/login') {
      signedIn = true
      return empty(firstId)
    }
    return json(csrf, signedIn ? otherId : null)
  })
  await assert.rejects(client.signInBrowser('one@example.invalid', 'fixture-password'), { status: 401 })
  await assert.rejects(client.request('/portfolios'), { status: 401 })
  assert.deepEqual(client.calls, ['GET /api/auth/csrf', 'POST /api/auth/login', 'GET /api/auth/csrf'])
})
