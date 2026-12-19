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

const MOEX_HOLIDAYS = new Set(['01-01', '01-02', '01-07', '02-23', '03-08', '05-01', '05-09', '06-12', '11-04', '12-31'])

function isSession(date) {
  const dow = date.getUTCDay()
  if (dow === 0 || dow === 6) return false
  return !MOEX_HOLIDAYS.has(date.toISOString().slice(5, 10))
}

function sessions(from, till) {
  const days = []
  if (!from || !till) return days
  const end = new Date(till + 'T00:00:00Z')
  for (let day = new Date(from + 'T00:00:00Z'); day <= end; day.setUTCDate(day.getUTCDate() + 1)) {
    if (isSession(day)) days.push(day.toISOString().slice(0, 10))
  }
  return days
}

function fixturePrice(ticker, date) {
  if (ticker === 'E8SBER' || ticker === 'SBER') {
    if (date < '2026-11-02') return 300
    if (date < '2026-12-15') return 330
    return 350
  }
  if (ticker === 'E8FUND') return 4000
  return 300
}

function market(res, path, query) {
  const info = /^\/iss\/securities\/([A-Z0-9._-]+)\.json$/.exec(path)
  if (info) {
    const ticker = info[1]
    const cards = {
      SBER: ['RU0009029540', 'common_share', 'Сбер — демо', 'TQBR', 'shares'],
      E8SBER: ['RU0009029540', 'common_share', 'Сбер — демо', 'TQBR', 'shares'],
      E8FUND: ['RU000A101X76', 'etf', 'Фонд E8', 'TQBR', 'shares'],
      E8OFZ: ['RU000A1038V6', 'bond', 'ОФЗ E8 выпуск 1', 'TQOB', 'bonds'],
    }[ticker]
    if (cards) {
      return json(res, 200, {
        ...table('description', ['name', 'value'], [
          ['SECID', ticker], ['ISIN', cards[0]], ['TYPE', cards[1]], ['SHORTNAME', cards[2]], ['CURRENCYID', 'RUB'],
        ]),
        ...table('boards', ['secid', 'boardid', 'is_primary', 'engine', 'market'], [[ticker, cards[3], 1, 'stock', cards[4]]]),
      })
    }
  }
  const quote = /^\/iss\/engines\/stock\/markets\/shares\/boards\/TQBR\/securities\/(SBER|E8SBER|E8FUND)(?:\/(trades|candles))?\.json$/.exec(path)
  if (quote) {
    const [, ticker, kind] = quote
    const now = new Date(Date.now() + 3 * 3600_000).toISOString()
    if (kind === 'trades') return json(res, 200, table('trades', ['SECID', 'BOARDID', 'PRICE', 'TRADEDATE', 'TRADETIME'],
      [[ticker, 'TQBR', fixturePrice(ticker, now.slice(0, 10)), now.slice(0, 10), now.slice(11, 19)]]))
    if (kind === 'candles') {
      if (ticker === 'SBER') return json(res, 200, table('candles', ['begin', 'open', 'high', 'low', 'close', 'volume'], []))
      const rows = sessions(query.get('from'), query.get('till')).map(day => {
        const price = fixturePrice(ticker, day)
        return [day + 'T00:00:00', price, price, price, price, 100]
      })
      return json(res, 200, table('candles', ['begin', 'open', 'high', 'low', 'close', 'volume'], rows))
    }
    const lot = ticker === 'E8FUND' ? 1 : 10
    return json(res, 200, table('securities', ['SECID', 'BOARDID', 'CURRENCYID', 'LOTSIZE'], [[ticker, 'TQBR', 'RUB', lot]]))
  }
  if (/^\/iss\/engines\/stock\/markets\/bonds\/boards\/TQOB\/securities\/E8OFZ\.json$/.test(path)) {
    return json(res, 200, table('securities', ['SECID', 'BOARDID', 'CURRENCYID', 'LOTSIZE', 'FACEUNIT', 'FACEVALUE'],
      [['E8OFZ', 'TQOB', 'RUB', 1, 'RUB', 1000]]))
  }
  if (/^\/iss\/history\/engines\/stock\/markets\/bonds\/boards\/TQOB\/securities\/E8OFZ\.json$/.test(path)) {
    const all = sessions(query.get('from'), query.get('till')).map(day =>
      ['E8OFZ', 'TQOB', day, 100, 1000, 10, 'RUB', 'RUB', 10])
    const start = Number(query.get('start') || 0)
    const page = all.slice(start, start + 100)
    return json(res, 200, {
      ...table('history', ['SECID', 'BOARDID', 'TRADEDATE', 'CLOSE', 'FACEVALUE', 'ACCINT', 'CURRENCYID', 'FACEUNIT', 'VOLUME'], page),
      ...table('history.cursor', ['INDEX', 'TOTAL', 'PAGESIZE'], [[start, all.length, 100]]),
    })
  }
  const bondization = /^\/iss\/statistics\/engines\/stock\/markets\/bonds\/bondization\/(RU000A1038V6|RU000A1048A1)\.json$/.exec(path)
  if (bondization) {
    const isin = bondization[1]
    const allRows = isin === 'RU000A1038V6'
      ? [
        [isin, '2026-12-05', 42.5, 42.5, 8.5, 'SUR'],
        [isin, '2026-12-25', 42.5, 42.5, 8.5, 'SUR'],
        [isin, '2026-12-25', 42.5, 42.5, 8.5, 'RUB'],
        [isin, '2027-01-20', 42.5, 42.5, 8.5, 'SUR'],
      ]
      : [[isin, '2026-12-28', null, null, null, 'SUR']]
    const from = query.get('from') || '0000-01-01'
    const till = query.get('till') || '9999-12-31'
    const filtered = allRows.filter(row => row[1] >= from && row[1] <= till)
    const start = Number(query.get('start') || 0)
    const limit = Number(query.get('limit') || 100)
    const page = filtered.slice(start, start + limit)
    return json(res, 200, {
      ...table('coupons', ['isin', 'coupondate', 'value', 'value_rub', 'valueprc', 'faceunit'], page),
      ...table('coupons.cursor', ['INDEX', 'TOTAL', 'PAGESIZE'], [[start, filtered.length, limit]]),
    })
  }
  return status(res, 404)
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
        let mode = ''
        try { mode = readFileSync('/tmp/e8-portfolio-mode', 'utf8') } catch { /* default fixture */ }
        if (mode === 'analytics') {
          const mv = (units, nano = 0) => ({ currency: 'rub', units: String(units), nano })
          return json(res, 200, { accountId: otherAccount, positions: [
            { figi: 'E8FIXTURE001', ticker: 'E8SBER', instrumentName: 'Сбер E8', instrumentType: 'share',
              quantity: { units: '80' }, currentPrice: mv(350) },
            { figi: 'E8FIXTURE002', ticker: 'E8OFZ', instrumentName: 'ОФЗ E8 выпуск 1', instrumentType: 'bond',
              quantity: { units: '20' }, currentPrice: mv(1000), currentNkd: mv(10) },
            { figi: 'E8FIXTURE003', ticker: 'E8FUND', instrumentName: 'Фонд E8', instrumentType: 'etf',
              quantity: { units: '5' }, currentPrice: mv(4000) },
          ], totalAmountPortfolio: mv(106538), totalAmountShares: mv(28000), totalAmountBonds: mv(20200),
            totalAmountEtf: mv(20000), totalAmountCurrencies: mv(38338) })
        }
        if (mode === 'block4a' || mode === 'block4a-unavailable') {
          const mv = (units, nano = 0) => ({ currency: 'rub', units: String(units), nano })
          return json(res, 200, { accountId: otherAccount, positions: [
            { figi: 'E8FIXTURE001', ticker: 'E8SBER', instrumentName: 'Сбер E8', instrumentType: 'share',
              quantity: { units: '30' }, currentPrice: mv(350) },
          ], totalAmountPortfolio: mv(15000), totalAmountShares: mv(10500), totalAmountCurrencies: mv(4500) })
        }
        return json(res, 200, { accountId: otherAccount, positions: [
          { figi: 'E8OTHER', ticker: 'E8OTHER', instrumentType: 'share', quantity: { units: '7' },
            currentPrice: { currency: 'rub', units: '50' } },
        ], totalAmountPortfolio: { currency: 'rub', units: '351' } })
      }
      if (req.url === brokerPrefix + 'GetSandboxPortfolio' && args.accountId === account) {
        let mode = ''
        try { mode = readFileSync('/tmp/e8-portfolio-mode', 'utf8') } catch { /* default fixture */ }
        if (mode === 'error' || mode === 'block4a-unavailable') return status(res, 503)
        if (mode === 'empty') return json(res, 200, { accountId: account })
        if (mode === 'slow') await new Promise(resolve => setTimeout(resolve, 750))
        const money = (units, nano = 0) => ({ currency: 'rub', units: String(units), nano })
        if (mode === 'block4a') {
          return json(res, 200, {
            accountId: account,
            positions: [
              { figi: 'E8FIXTURE001', ticker: 'E8SBER', instrumentName: 'Сбер E8', instrumentType: 'share',
                quantity: { units: '50' }, currentPrice: money(350) },
              { figi: 'E8NOTICKER', ticker: 'BBG004730N88', instrumentName: 'Акция без тикера E8', instrumentType: 'share',
                quantity: { units: '2' }, currentPrice: money(100) },
              { figi: 'E8FIXTURE002', ticker: 'E8OFZ', instrumentName: 'ОФЗ E8 выпуск 1', instrumentType: 'bond',
                quantity: { units: '10' }, currentPrice: money(1000), currentNkd: money(10) },
              { figi: 'E8FIXTURE003', ticker: 'E8FUND', instrumentName: 'Фонд E8', instrumentType: 'etf',
                quantity: { units: '5' }, currentPrice: money(4000) },
            ],
            totalAmountShares: money(17700),
            totalAmountBonds: money(10100),
            totalAmountEtf: money(20000),
            totalAmountCurrencies: money(5000),
            totalAmountPortfolio: money(52800),
          })
        }
        if (mode === 'coupons') {
          return json(res, 200, {
            accountId: account,
            positions: [
              { figi: 'E8FIXTURE002', ticker: 'E8OFZ', instrumentName: 'ОФЗ E8 выпуск 1', instrumentType: 'bond',
                quantity: { units: '10' }, currentPrice: money(1000), currentNkd: money(10) },
              { figi: 'E8FIXTURE005', ticker: 'E8FLOAT', instrumentName: 'Флоатер E8', instrumentType: 'bond',
                quantity: { units: '5' }, currentPrice: money(990), currentNkd: money(0) },
            ],
            totalAmountBonds: money(15050),
            totalAmountPortfolio: money(20050),
          })
        }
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
        if (args.accountId === account && mode === 'coupons') return json(res, 200, { money: [{ currency: 'rub', units: '5000', nano: 0 }], blocked: [], limitsLoadingInProgress: false })
        if (args.accountId === account && mode === 'block4a') return json(res, 200, { money: [{ currency: 'rub', units: '5000', nano: 0 }], blocked: [], limitsLoadingInProgress: false })
        if (args.accountId === otherAccount && (mode === 'block4a' || mode === 'block4a-unavailable')) return json(res, 200, { money: [{ currency: 'rub', units: '4500', nano: 0 }], blocked: [], limitsLoadingInProgress: false })
        if (args.accountId === account && mode.startsWith('bonds-')) return json(res, 200, { money: [{ currency: 'RUB', units: '10000' }] })
        if (args.accountId === otherAccount && mode === 'analytics') return json(res, 200, {
          money: [{ currency: 'rub', units: '38338', nano: 0 }], blocked: [], limitsLoadingInProgress: false })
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
        let mode = ''
        try { mode = readFileSync('/tmp/e8-portfolio-mode', 'utf8') } catch { /* default fixture */ }
        if (mode === 'coupons' && args.id === 'E8FIXTURE002') return json(res, 200, {
          instrument: { figi: 'E8FIXTURE002', ticker: 'E8OFZ', name: 'ОФЗ E8 выпуск 1', isin: 'RU000A1038V6' },
        })
        if (mode === 'block4a' && args.id === 'E8FIXTURE002') return json(res, 200, {
          instrument: { figi: 'E8FIXTURE002', ticker: 'E8OFZ', name: 'ОФЗ E8 выпуск 1', isin: 'RU000A1038V6' },
        })
        if (mode === 'block4a' && args.id === 'E8NOTICKER') return status(res, 404)
        if (mode === 'coupons' && args.id === 'E8FIXTURE005') return json(res, 200, {
          instrument: { figi: 'E8FIXTURE005', ticker: 'E8FLOAT', name: 'Флоатер E8', isin: 'RU000A1048A1' },
        })
        if (/^E8ORDER[0-9]+$/.test(args.id)) return json(res, 200, {
          instrument: { figi: args.id, ticker: args.id, name: `Облигация ${args.id}` },
        })
        const info = {
          E8FIXTURE001: ['E8SBER', 'Сбер E8'],
          E8FIXTURE002: ['E8OFZ', 'ОФЗ E8 выпуск 1'],
          E8FIXTURE003: ['E8FUND', 'Фонд E8'],
          E8FIXTURE004: ['E8OFZ2', 'ОФЗ E8 выпуск 2'],
        }[args.id]
        if (Array.isArray(info)) return json(res, 200, { instrument: { figi: args.id, ticker: info[0], name: info[1] } })
      }
      if (req.url === brokerPrefix + 'GetSandboxOperationsByCursor' && args.accountId === account) {
        let mode = ''
        try { mode = readFileSync('/tmp/e8-portfolio-mode', 'utf8') } catch { /* default fixture */ }
        if (mode === 'block4a') {
          const mv = (currency, units, nano = 0) => ({ currency, units: String(units), nano })
          const items = [
            { id: 'e8-b4a-div-dec-rub', date: '2026-12-05T10:00:00Z', ticker: 'E8SBER', figi: 'E8FIXTURE001',
              instrumentName: 'Сбер E8', type: 'OPERATION_TYPE_DIVIDEND', state: 'OPERATION_STATE_EXECUTED',
              payment: mv('rub', 300) },
            { id: 'e8-b4a-tax-dec-rub-1', date: '2026-12-05T11:00:00Z', ticker: 'E8SBER', figi: 'E8FIXTURE001',
              instrumentName: 'Сбер E8', type: 'OPERATION_TYPE_DIVIDEND_TAX', state: 'OPERATION_STATE_EXECUTED',
              payment: mv('rub', -30, -100_000_000) },
            { id: 'e8-b4a-tax-dec-rub-2', date: '2026-12-08T12:00:00Z', ticker: 'E8SBER', figi: 'E8FIXTURE001',
              instrumentName: 'Сбер E8', type: 'OPERATION_TYPE_DIVIDEND_TAX', state: 'OPERATION_STATE_EXECUTED',
              payment: mv('rub', -10) },
            { id: 'e8-b4a-tax-dec-canceled', date: '2026-12-09T12:00:00Z', ticker: 'E8SBER', figi: 'E8FIXTURE001',
              instrumentName: 'Сбер E8', type: 'OPERATION_TYPE_DIVIDEND_TAX', state: 'OPERATION_STATE_CANCELED',
              payment: mv('rub', -99) },
            { id: 'e8-b4a-div-nov-rub', date: '2026-11-10T10:00:00Z', ticker: 'E8SBER', figi: 'E8FIXTURE001',
              instrumentName: 'Сбер E8', type: 'OPERATION_TYPE_DIVIDEND', state: 'OPERATION_STATE_EXECUTED',
              payment: mv('rub', 100) },
            { id: 'e8-b4a-tax-nov-rub', date: '2026-11-10T11:00:00Z', ticker: 'E8SBER', figi: 'E8FIXTURE001',
              instrumentName: 'Сбер E8', type: 'OPERATION_TYPE_DIVIDEND_TAX', state: 'OPERATION_STATE_EXECUTED',
              payment: mv('rub', -12, -500_000_000) },
            { id: 'e8-b4a-tax-nov-usd', date: '2026-11-12T11:00:00Z', ticker: 'E8USD', figi: 'E8FIXTUREUSD',
              instrumentName: 'Акция USD E8', type: 'OPERATION_TYPE_DIVIDEND_TAX', state: 'OPERATION_STATE_EXECUTED',
              payment: mv('usd', -2, -250_000_000) },
            { id: 'e8-b4a-coupon-dec-rub', date: '2026-12-06T10:00:00Z', ticker: 'E8OFZ', figi: 'E8FIXTURE002',
              instrumentName: 'ОФЗ E8 выпуск 1', type: 'OPERATION_TYPE_COUPON', state: 'OPERATION_STATE_EXECUTED',
              payment: mv('rub', 42, 500_000_000) },
          ]
          // Add 200 buys (208 total) and paginate by 100 to match BrokerAcquisition limit=100.
          for (let i = 0; i < 200; i++) {
            const day = String((i % 20) + 1).padStart(2, '0')
            const month = String((i % 8) + 2).padStart(2, '0')
            items.push({
              id: `e8-b4a-buy-${i}`, date: `2026-${month}-${day}T09:00:00Z`, ticker: 'E8SBER', figi: 'E8FIXTURE001',
              instrumentName: 'Сбер E8', type: 'OPERATION_TYPE_BUY', state: 'OPERATION_STATE_EXECUTED',
              quantity: '1', price: mv('rub', 300), payment: mv('rub', -300),
            })
          }
          const start = args.cursor === 'b4a-p1' ? 100 : args.cursor === 'b4a-p2' ? 200 : 0
          const pageItems = items.slice(start, start + 100)
          const hasNext = start + 100 < items.length
          return json(res, 200, {
            hasNext,
            ...(hasNext ? { nextCursor: start === 0 ? 'b4a-p1' : 'b4a-p2' } : {}),
            items: pageItems,
          })
        }
        if (mode === 'coupons') {
          return json(res, 200, { hasNext: false, items: [
            { id: 'e8-coupon-fact-1', date: '2026-12-05T10:00:00Z', ticker: 'E8OFZ', figi: 'E8FIXTURE002',
              instrumentName: 'ОФЗ E8 выпуск 1', type: 'OPERATION_TYPE_COUPON', state: 'OPERATION_STATE_EXECUTED',
              payment: { currency: 'rub', units: '25', nano: 0 } },
          ] })
        }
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
        let mode = ''
        try { mode = readFileSync('/tmp/e8-portfolio-mode', 'utf8') } catch { /* default fixture */ }
        if (mode === 'block4a' || mode === 'block4a-unavailable') {
          const mv = (currency, units, nano = 0) => ({ currency, units: String(units), nano })
          return json(res, 200, { hasNext: false, items: [
            { id: 'e8-b4a-other-input', date: '2026-01-12T06:00:00Z', type: 'OPERATION_TYPE_INPUT',
              state: 'OPERATION_STATE_EXECUTED', payment: mv('rub', 15000) },
            { id: 'e8-b4a-other-buy', date: '2026-01-12T07:00:00Z', ticker: 'E8SBER', figi: 'E8FIXTURE001',
              instrumentName: 'Сбер E8', type: 'OPERATION_TYPE_BUY', state: 'OPERATION_STATE_EXECUTED',
              quantity: '30', price: mv('rub', 350), payment: mv('rub', -10500) },
            { id: 'e8-b4a-other-tax', date: '2026-12-07T10:00:00Z', ticker: 'E8SBER', figi: 'E8FIXTURE001',
              instrumentName: 'Сбер E8', type: 'OPERATION_TYPE_DIVIDEND_TAX', state: 'OPERATION_STATE_EXECUTED',
              payment: mv('rub', -777) },
          ] })
        }
        if (mode === 'analytics') {
          const mv = (units, nano = 0) => ({ currency: 'rub', units: String(units), nano })
          const fact = (id, date, type, extra) => ({ id, date, type, state: 'OPERATION_STATE_EXECUTED', ...extra })
          return json(res, 200, { hasNext: false, items: [
            { id: 'e8-cash-0', type: 'OPERATION_TYPE_INPUT', state: 'OPERATION_STATE_EXECUTED', payment: { currency: 'rub', units: '888', nano: 0 }, date: '2026-01-03T03:04:05Z' },
            fact('e8-a-input', '2026-01-12T06:00:00Z', 'OPERATION_TYPE_INPUT', { payment: mv(100000) }),
            fact('e8-a-buy-share', '2026-01-12T07:00:00Z', 'OPERATION_TYPE_BUY', {
              figi: 'E8FIXTURE001', ticker: 'E8SBER', instrumentName: 'Сбер E8', instrumentType: 'share',
              quantity: '100', price: mv(300), payment: mv(-30000), commission: mv(10) }),
            fact('e8-a-buy-bond', '2026-01-13T07:00:00Z', 'OPERATION_TYPE_BUY', {
              figi: 'E8FIXTURE002', ticker: 'E8OFZ', instrumentName: 'ОФЗ E8 выпуск 1', instrumentType: 'bond',
              quantity: '20', price: mv(1000), payment: mv(-20000) }),
            fact('e8-a-buy-fund', '2026-01-14T07:00:00Z', 'OPERATION_TYPE_BUY', {
              figi: 'E8FIXTURE003', ticker: 'E8FUND', instrumentName: 'Фонд E8', instrumentType: 'etf',
              quantity: '5', price: mv(4000), payment: mv(-20000) }),
            fact('e8-a-sell-share', '2026-03-10T07:00:00Z', 'OPERATION_TYPE_SELL', {
              figi: 'E8FIXTURE001', ticker: 'E8SBER', instrumentName: 'Сбер E8', instrumentType: 'share',
              quantity: '20', price: mv(330), payment: mv(6600), commission: mv(6) }),
            fact('e8-a-dividend', '2026-04-15T07:00:00Z', 'OPERATION_TYPE_DIVIDEND', {
              figi: 'E8FIXTURE001', ticker: 'E8SBER', instrumentName: 'Сбер E8', instrumentType: 'share',
              payment: mv(500) }),
            fact('e8-a-coupon', '2026-05-20T07:00:00Z', 'OPERATION_TYPE_COUPON', {
              figi: 'E8FIXTURE002', ticker: 'E8OFZ', instrumentName: 'ОФЗ E8 выпуск 1', instrumentType: 'bond',
              payment: mv(400) }),
            fact('e8-a-tax', '2026-06-10T07:00:00Z', 'OPERATION_TYPE_DIVIDEND_TAX', {
              figi: 'E8FIXTURE001', ticker: 'E8SBER', instrumentName: 'Сбер E8', instrumentType: 'share',
              payment: mv(-50) }),
            fact('e8-a-output', '2026-06-11T07:00:00Z', 'OPERATION_TYPE_OUTPUT', { payment: mv(-5000) }),
            fact('e8-a-input-dec', '2026-12-10T07:00:00Z', 'OPERATION_TYPE_INPUT', { payment: mv(5000) }),
          ] })
        }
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
      if (req.method === 'GET' && url.pathname.startsWith('/iss/')) return market(res, url.pathname, url.searchParams)
      return await telegram(req, res, url)
    } catch { return status(res, 400) }
  }).listen(8083, '0.0.0.0')
} else {
  throw new Error('Specify http or broker')
}