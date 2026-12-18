import { createServer } from 'node:http'
import { createServer as createTlsServer } from 'node:https'
import { readFileSync } from 'node:fs'

const fixtureBot = '/bote8-demo-telegram-fixture/'
const brokerPrefix = '/rest/tinkoff.public.invest.api.contract.v1.SandboxService/'
const account = 'e8-demo-sandbox-account'
const otherAccount = 'e8-demo-other-account'
const updates = []
const sent = []
let nextId = 1

const json = (res, code, data) => res.writeHead(code, { 'Content-Type': 'application/json' }).end(JSON.stringify(data))
const ok = (res, result) => json(res, 200, { ok: true, result })
const status = (res, code) => res.writeHead(code).end()
const table = (name, columns, data) => ({ [name]: { columns, data } })

async function readJson(req) {
  let body = ''
  for await (const chunk of req) {
    body += chunk
    if (body.length > 8192) throw new Error('fixture body too large')
  }
  return JSON.parse(body)
}

async function telegram(req, res, url) {
  const path = url.pathname
  if (req.method === 'GET' && path === fixtureBot + 'getMe') {
    return ok(res, { id: 1, is_bot: true, first_name: 'E8 Fixture', username: 'e8_demo_fixture_bot' })
  }
  if (req.method === 'GET' && path === fixtureBot + 'getUpdates') {
    const offset = Number(url.searchParams.get('offset'))
    while (updates.length && updates[0].update_id < offset) updates.shift()
    return ok(res, updates)
  }
  if (req.method === 'POST' && path === fixtureBot + 'sendMessage') {
    const { chat_id: chatId, text } = await readJson(req)
    sent.push({ chatId: Number(chatId), text })
    return ok(res, { message_id: sent.length })
  }
  // Control routes are reached only with docker compose exec, never from the browser.
  if (req.method === 'GET' && path === '/__control/sent') return json(res, 200, sent)
  if (req.method === 'POST' && path === '/__control/push') {
    const { chatId, text } = await readJson(req)
    const id = nextId++
    updates.push({ update_id: id, message: { message_id: id, chat: { id: chatId, type: 'private' }, text } })
    return json(res, 200, { id })
  }
  return status(res, 404)
}

function market(res, path) {
  const info = /^\/iss\/securities\/([A-Z0-9._-]+)\.json$/.exec(path)
  if (info && ['SBER', 'E8SBER'].includes(info[1])) {
    const ticker = info[1]
    return json(res, 200, {
      ...table('description', ['name', 'value'], [
        ['SECID', ticker], ['ISIN', 'RU0009029540'], ['TYPE', 'common_share'], ['SHORTNAME', 'Сбер — демо'], ['CURRENCYID', 'RUB'],
      ]),
      ...table('boards', ['secid', 'boardid', 'is_primary', 'engine', 'market'], [[ticker, 'TQBR', 1, 'stock', 'shares']]),
    })
  }
  const quote = /^\/iss\/engines\/stock\/markets\/shares\/boards\/TQBR\/securities\/(SBER|E8SBER)(?:\/(trades|candles))?\.json$/.exec(path)
  if (!quote) return status(res, 404)
  const [, ticker, kind] = quote
  const now = new Date(Date.now() + 3 * 3600_000).toISOString()
  if (kind === 'trades') return json(res, 200, table('trades', ['SECID', 'BOARDID', 'PRICE', 'TRADEDATE', 'TRADETIME'],
    [[ticker, 'TQBR', 300, now.slice(0, 10), now.slice(11, 19)]]))
  if (kind === 'candles') return json(res, 200, table('candles', ['begin', 'open', 'high', 'low', 'close', 'volume'], []))
  return json(res, 200, table('securities', ['SECID', 'BOARDID', 'CURRENCYID', 'LOTSIZE'], [[ticker, 'TQBR', 'RUB', 10]]))
}

if (process.argv[2] === 'broker') {
  createTlsServer({ cert: readFileSync('/fixtures/tls/server.pem'), key: readFileSync('/fixtures/tls/server.key') }, async (req, res) => {
    if (req.method !== 'POST' || req.headers.authorization !== 'Bearer synthetic-e8-demo-token') return status(res, 403)
    try {
      const args = await readJson(req)
      if (req.url === brokerPrefix + 'GetSandboxAccounts') {
        return json(res, 200, { accounts: [account, otherAccount].map(id => ({
          id, status: 'ACCOUNT_STATUS_OPEN', accessLevel: 'ACCOUNT_ACCESS_LEVEL_READ_ONLY',
        })) })
      }
      if (req.url === brokerPrefix + 'GetSandboxPortfolio' && args.accountId === otherAccount) {
        return json(res, 200, { accountId: otherAccount, positions: [
          { figi: 'E8OTHER', ticker: 'E8OTHER', instrumentType: 'share', quantity: { units: '7' },
            currentPrice: { currency: 'rub', units: '50' } },
        ], totalAmountPortfolio: { currency: 'rub', units: '351' } })
      }
      if (req.url === brokerPrefix + 'GetSandboxPortfolio' && args.accountId === account) {
        let mode = ''
        try { mode = readFileSync('/tmp/e8-portfolio-mode', 'utf8') } catch { /* default fixture */ }
        if (mode === 'error') return status(res, 503)
        if (mode === 'empty') return json(res, 200, { accountId: account })
        if (mode === 'slow') await new Promise(resolve => setTimeout(resolve, 750))
        const money = (units, nano = 0) => ({ currency: 'rub', units: String(units), nano })
        if (mode.startsWith('bonds-currency-')) {
          const large = /^bonds-currency-(first|last)/.test(mode)
          const positions = Array.from({ length: large ? 20 : 1 }, (_, i) => ({
            figi: i === 0 ? 'E8FIXTURE002' : `E8ORDER${i}`, instrumentType: 'bond',
            quantity: { units: '20' }, currentPrice: money(998), currentNkd: money(2),
          }))
          const currency = { figi: mode.endsWith('unknown') ? 'E8CASHUNKNOWN' : mode.endsWith('foreign') ? 'E8CASHUSD' : 'E8CASHRUB',
            ticker: 'RUB', instrumentType: 'currency', quantity: { units: '10000' } }
          if (mode.includes('-first')) positions.unshift(currency)
          else positions.push(currency)
          return json(res, 200, { accountId: account, positions,
            ...(mode.endsWith('-totals') ? { totalAmountShares: money(0), totalAmountBonds: money(400000), totalAmountEtf: money(0) } : {}),
          })
        }
        if (mode.startsWith('bonds-')) {
          const stocks = ['bonds-balanced', 'bonds-underweight', 'bonds-two', 'bonds-cash-unavailable'].includes(mode)
          const positions = [{ figi: 'E8FIXTURE002', ticker: 'E8OFZ', instrumentType: 'bond',
            quantity: { units: ['bonds-underweight', 'bonds-cash-unavailable'].includes(mode) ? '10' : mode === 'bonds-two' ? '3' : '20' },
            ...(mode === 'bonds-missing-price' ? {} : { currentPrice: mode === 'bonds-two' ? money(987, 120000000) : money(1000) }),
            ...(mode.startsWith('bonds-missing-nkd') ? {} : { currentNkd: mode === 'bonds-two' ? money(12, 340000000) : money(0) }),
          }]
          if (stocks) positions.unshift({ figi: 'E8FIXTURE001', ticker: 'E8SBER', instrumentType: 'share',
            quantity: { units: '100' }, currentPrice: money(300) })
          if (mode === 'bonds-two') positions.push({ figi: 'E8FIXTURE004', ticker: 'E8OFZ2', instrumentType: 'bond',
            quantity: { units: '8' }, currentPrice: money(990), currentNkd: money(5, 120000000) })
          const aggregate = { 'bonds-only': money(20000), 'bonds-balanced': money(20000),
            'bonds-underweight': money(10000), 'bonds-two': money(10960),
            'bonds-missing-nkd-with-total': money(20000), 'bonds-cash-unavailable': money(10000) }[mode]
          return json(res, 200, { accountId: account, positions,
            ...(stocks ? { totalAmountShares: money(30000) } : {}),
            ...(aggregate ? { totalAmountBonds: aggregate } : {}),
            ...(['bonds-only-no-totals', 'bonds-cash-unavailable'].includes(mode) ? {} : { totalAmountCurrencies: money(10000) }),
          })
        }
        const positions = [
          { figi: 'E8FIXTURE001', instrumentType: 'share', quantity: { units: '20' }, currentPrice: money(300, 1) },
          { figi: 'E8FIXTURE002', instrumentType: 'bond', quantity: { units: '1', nano: 250000000 },
            currentPrice: money(1000), currentNkd: money(12, 340000000) },
          { figi: 'E8FIXTURE003', ticker: 'E8FUND', instrumentType: 'etf', quantity: { units: '3' }, currentPrice: money(10) },
        ]
        if (mode === 'partial') positions.push(
          { figi: 'E8FUTURE', ticker: 'E8FUTURE', instrumentType: 'futures', quantity: { units: '1' } },
          { figi: 'E8UNKNOWN', instrumentType: null, quantity: null },
        )
        return json(res, 200, { accountId: account, positions,
          totalAmountPortfolio: money(7325), totalAmountShares: money(6000, 20), totalAmountBonds: money(1265),
          totalAmountEtf: money(30), totalAmountCurrencies: money(30),
        })
      }
      if (req.url === brokerPrefix + 'GetSandboxPositions' && [account, otherAccount].includes(args.accountId)) {
        let mode = ''
        try { mode = readFileSync('/tmp/e8-portfolio-mode', 'utf8') } catch { /* default fixture */ }
        if (args.accountId === account && mode === 'bonds-cash-unavailable') return status(res, 503)
        if (args.accountId === account && mode.startsWith('bonds-')) return json(res, 200, { money: [{ currency: 'RUB', units: '10000' }] })
        return json(res, 200, { money: [{ currency: 'rub', units: args.accountId === account ? '29' : '5', nano: 500000000 }],
          blocked: [{ currency: 'rub', units: '2' }], limitsLoadingInProgress: false })
      }
      if (req.url === '/rest/tinkoff.public.invest.api.contract.v1.InstrumentsService/CurrencyBy'
          && args.idType === 'INSTRUMENT_ID_TYPE_FIGI') {
        if (args.id === 'E8CASHRUB' || args.id === 'E8CASHUSD') return json(res, 200, {
          instrument: { figi: args.id, ticker: 'RUB', isoCurrencyName: args.id === 'E8CASHRUB' ? 'RUB' : 'USD' },
        })
        return status(res, 404)
      }
      if (req.url === '/rest/tinkoff.public.invest.api.contract.v1.InstrumentsService/GetInstrumentBy'
          && args.idType === 'INSTRUMENT_ID_TYPE_FIGI') {
        if (/^E8ORDER[0-9]+$/.test(args.id)) return json(res, 200, {
          instrument: { figi: args.id, ticker: args.id, name: `Облигация ${args.id}` },
        })
        const info = {
          E8FIXTURE001: ['E8SBER', 'Сбер E8'],
          E8FIXTURE002: ['E8OFZ', 'ОФЗ E8 выпуск 1'],
          E8FIXTURE004: ['E8OFZ2', 'ОФЗ E8 выпуск 2'],
        }[args.id]
        if (Array.isArray(info)) return json(res, 200, { instrument: { figi: args.id, ticker: info[0], name: info[1] } })
      }
      if (req.url === brokerPrefix + 'GetSandboxOperationsByCursor' && args.accountId === account) {
        let mode = ''
        try { mode = readFileSync('/tmp/e8-portfolio-mode', 'utf8') } catch { /* default fixture */ }
        if (mode === 'payment-journal') {
          const payouts = [
            ['first', '2026-01-30T21:15:00Z', 11], ['second', '2026-01-30T22:30:00Z', 12],
            ['next-month', '2026-01-31T21:15:00Z', 13],
          ].map(([id, date, units]) => ({ id: 'e8-div-' + id, date, ticker: 'E8SBER', figi: 'E8FIXTURE001', instrumentName: 'Сбер E8',
            type: 'OPERATION_TYPE_DIVIDEND', state: 'OPERATION_STATE_EXECUTED', payment: { currency: 'rub', units: String(units), nano: 0 } }))
          return json(res, 200, { hasNext: false, items: payouts })
        }
        const items = Array.from({length: 26}, (_, index) => ({
          id: `e8-cash-${index}`, type: 'OPERATION_TYPE_INPUT', state: 'OPERATION_STATE_EXECUTED',
          payment: {currency: 'rub', units: String(index + 1)}, date: '2026-01-02T03:04:05Z',
        }))
        if (mode === 'history-next') items.push({ id: 'e8-new-cash', type: 'OPERATION_TYPE_INPUT',
          state: 'OPERATION_STATE_EXECUTED', payment: {currency: 'rub', units: '777', nano: 0}, date: '2026-01-03T03:04:05Z' })
        return json(res, 200, { hasNext: false, items })
      }
      if (req.url === brokerPrefix + 'GetSandboxOperationsByCursor' && args.accountId === otherAccount) {
        return json(res, 200, { hasNext: false, items: [{ id: 'e8-cash-0', type: 'OPERATION_TYPE_INPUT',
          state: 'OPERATION_STATE_EXECUTED', payment: {currency: 'rub', units: '888', nano: 0}, date: '2026-01-03T03:04:05Z' }] })
      }
      return status(res, 404)
    } catch { return status(res, 400) }
  }).listen(443, '0.0.0.0')
} else if (process.argv[2] === 'http') {
  createServer(async (req, res) => {
    const url = new URL(req.url, 'http://fixtures')
    try {
      if (req.method === 'GET' && url.pathname.startsWith('/iss/')) return market(res, url.pathname)
      return await telegram(req, res, url)
    } catch { return status(res, 400) }
  }).listen(8083, '0.0.0.0')
} else {
  throw new Error('Specify http or broker')
}
