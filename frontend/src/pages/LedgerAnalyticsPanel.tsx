import { useEffect, useState } from 'react'
import { Link } from 'react-router-dom'
import { CartesianGrid, Line, LineChart, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts'
import { request } from '../api/client'
import { formatDate } from '../api/format'
import { ledgerChartPoints, ledgerDecimal, ledgerPercent, ledgerReason } from '../api/ledgerAnalytics'
import type { LedgerAccount, LedgerBenchmark, LedgerCalendar, LedgerHistory, LedgerSummary, LedgerXirr, NativeMoney } from '../api/ledgerAnalytics'

const displayDate = (date: string | null) => date ? formatDate(date) : 'Неизвестна'
const label = (account: LedgerAccount) => `${account.mode === 'MANUAL' ? 'Ручной' : 'Брокерский'} · ${account.accountId.slice(0, 8)}`
const endpoint = (id: string) => `/ledger-accounts/${encodeURIComponent(id)}/analytics`
const native = (values: NativeMoney) => Object.entries(values).map(([currency, value]) => ledgerDecimal(value, currency)).join('; ') || 'Нет подтверждённых сумм'

export default function LedgerAnalyticsPanel({ view, ticker }: { view: 'dashboard' | 'calendar' | 'security'; ticker?: string }) {
  const [accounts, setAccounts] = useState<LedgerAccount[]>([])
  const [selection, select] = useState('')
  const [error, setError] = useState('')
  useEffect(() => {
    const abort = new AbortController()
    request<LedgerAccount[]>('/ledger-accounts', { signal: abort.signal }).then(next => {
      if (!abort.signal.aborted) { setAccounts(next); select(next[0]?.accountId ?? '') }
    }).catch(() => { if (!abort.signal.aborted) setError('Не удалось загрузить журналы счетов.') })
    return () => abort.abort()
  }, [])

  if (error) return <p role="alert">{error}</p>
  if (!selection) return null
  return <section className="card" aria-label="Аналитика журнала">
    <h2 className="card-title">{view === 'calendar' ? 'Выплаты по журналу счёта' : 'Аналитика журнала счёта'}</h2>
    <p className="muted">Отдельно от старого портфеля; суммы и позиции не складываются.</p>
    <label className="portfolio-select">Журнал счёта:{' '}
      <select value={selection} onChange={event => select(event.target.value)}>
        {accounts.map(account => <option key={account.accountId} value={account.accountId}>{label(account)}</option>)}
      </select>
    </label>
    {view === 'calendar' ? <Calendar key={selection} account={selection} /> :
      <Financials key={selection} account={selection} ticker={ticker} dashboard={view === 'dashboard'} />}
  </section>
}

function Financials({ account, ticker, dashboard }: { account: string; ticker?: string; dashboard: boolean }) {
  const [result, setResult] = useState<LedgerSummary | null>(null)
  const [error, setError] = useState(false)
  useEffect(() => {
    const abort = new AbortController()
    request<LedgerSummary>(endpoint(account), { signal: abort.signal }).then(r => {
      if (!abort.signal.aborted) setResult(r)
    }).catch(() => { if (!abort.signal.aborted) setError(true) })
    return () => abort.abort()
  }, [account])
  if (error) return <p role="alert">Не удалось загрузить финансовые итоги журнала.</p>
  if (!result) return <p>Загрузка журнала…</p>
  const positions = result.positions.filter(position => !ticker || position.ticker === ticker)
  return <>
    {result.reasons.length > 0 && <p className="muted">{result.reasons.map(ledgerReason).join(' ')}</p>}
    {dashboard && <dl>
      <dt>Себестоимость открытых позиций</dt><dd>{ledgerDecimal(result.costBasis, result.currency)}</dd>
      <dt>Реализованный P&amp;L</dt><dd data-e6="realized">{ledgerDecimal(result.realizedPnl, result.currency)}</dd>
      <dt>Нереализованный P&amp;L</dt><dd>{ledgerDecimal(result.unrealizedPnl, result.currency)} {ledgerReason(result.valuationReason)}</dd>
      <dt>Деньги по подтверждённым движениям</dt><dd>{native(result.cash)}</dd>
      <dt>Подтверждённые комиссии</dt><dd>{native(result.fees)}</dd>
      <dt>Подтверждённый налог за вычетом возвратов</dt><dd>{native(result.taxes)}</dd>
      <dt>Зачисленные выплаты</dt><dd>{native(result.payoutCredits)}</dd>
      <dt>Подтверждённая валовая часть выплат</dt><dd>{native(result.grossPayouts)}</dd>
      <dt>Подтверждённая чистая часть выплат</dt><dd>{native(result.netPayouts)}</dd>
      <dt>Учтённый НКД</dt><dd>{native(result.accruedInterest)}</dd>
      <dt>Денежный возврат номинала</dt><dd>{native(result.principalCredits)}</dd>
    </dl>}
    {positions.length === 0 ? <p data-e6="holds">{result.reasons.includes('account_history_unconfirmed')
      ? 'Остаток не установлен.' : 'Открытых позиций нет.'}</p> : <ul>{positions.map(position =>
      <li key={position.instrumentId}>
        <Link to={`/security/${encodeURIComponent(position.ticker)}`}>{position.ticker}</Link>{' · '}{ledgerDecimal(position.quantity)} шт.
        {' · себестоимость '}{ledgerDecimal(position.costBasis, result.currency)}
        {position.nominal && <> · номинал {ledgerDecimal(position.nominal, position.nominalCurrency)}</>}
        {position.cleanTradeBasis && <> · чистая торговая база {ledgerDecimal(position.cleanTradeBasis, result.currency)}</>}
      </li>)}</ul>}
    {dashboard && <Period account={account} firstDay={result.firstFactDay} asOf={result.asOf} />}
  </>
}

function shift(day: string, days: number) {
  const date = new Date(`${day}T00:00:00Z`)
  date.setUTCDate(date.getUTCDate() + days)
  return date.toISOString().slice(0, 10)
}

function Period({ account, firstDay, asOf }: { account: string; firstDay: string | null; asOf: string }) {
  const end = shift(asOf, -1)
  const recent = shift(end, -30)
  const [from, setFrom] = useState(firstDay && firstDay > recent && firstDay < end ? firstDay : recent)
  const [through, setThrough] = useState(end)
  const [mode, setMode] = useState('confirmed')
  const [history, setHistory] = useState<LedgerHistory | null>(null)
  const [xirr, setXirr] = useState<LedgerXirr | null>(null)
  const [benchmark, setBenchmark] = useState<LedgerBenchmark | null>(null)
  const [errors, setErrors] = useState<string[]>([])
  const valid = !!from && !!through && from < through && through <= end
  useEffect(() => {
    setHistory(null); setXirr(null); setBenchmark(null); setErrors([])
    if (!valid) return
    const abort = new AbortController()
    const query = new URLSearchParams({ from, through })
    const handle = <T,>(kind: string, suffix: string, set: (data: T) => void) => {
      request<T>(`${endpoint(account)}/${suffix}`, { signal: abort.signal }).then(data => {
        if (!abort.signal.aborted) set(data)
      }).catch(() => { if (!abort.signal.aborted) setErrors(previous => [...previous, kind]) })
    }
    handle<LedgerHistory>('История стоимости', `history?${query}`, setHistory)
    handle<LedgerXirr>('XIRR', `xirr?${query}&mode=${mode}`, setXirr)
    if (mode === 'confirmed') handle<LedgerBenchmark>('MCFTR', `benchmark?${query}`, setBenchmark)
    return () => abort.abort()
  }, [account, from, through, mode, valid])

  return <div>
    <h3>История и доходность</h3>
    <label>Начало <input aria-label="Начало периода" type="date" value={from} max={end} onChange={event => setFrom(event.target.value)} /></label>{' '}
    <label>Конец <input aria-label="Конец периода" type="date" value={through} max={end} onChange={event => setThrough(event.target.value)} /></label>{' '}
    <label>Режим XIRR <select value={mode} onChange={event => setMode(event.target.value)}>
      <option value="confirmed">За подтверждённый период</option><option value="inception">От начала истории</option>
    </select></label>
    {!valid && <p>Начало должно предшествовать концу; текущий день МСК ещё не завершён.</p>}
    {errors.map(error => <p role="alert" key={error}>{error}: не удалось загрузить.</p>)}
    {xirr && <p data-e6="xirr">Годовой XIRR ({xirr.currency}, {xirr.method}): <strong>{ledgerPercent(xirr.annualRate)}</strong>
      {' · '}{ledgerReason(xirr.reason)}</p>}
    {benchmark && <p data-e6="benchmark">Сравнение с {benchmark.series} ({benchmark.source}): недоступно. {ledgerReason(benchmark.reason)}</p>}
    {history && <>
      <div style={{ width: '100%', height: 190 }} aria-label="Дневная стоимость в RUB по МСК">
        <ResponsiveContainer width="100%" height="100%">
          <LineChart data={ledgerChartPoints(history.points)}>
            <CartesianGrid strokeDasharray="3 3" /><XAxis dataKey="date" /><YAxis />
            <Tooltip formatter={(_value, _name, item) => ledgerDecimal(item.payload.value, history.currency)} />
            <Line dataKey="chartValue" connectNulls={false} isAnimationActive={false} stroke="currentColor" />
          </LineChart>
        </ResponsiveContainer>
      </div>
      {history.points.some(point => point.value == null) && <p data-e6="gap">Разрывы на графике: нет подтверждённой оценки для отдельных дат.</p>}
      <details><summary>Дневные значения и причины разрывов ({history.zone})</summary>
        <ul>{history.points.map(point => <li key={point.date}>{displayDate(point.date)} · {ledgerDecimal(point.value, history.currency)}
          {' '}{ledgerReason(point.reason)}</li>)}</ul></details>
    </>}
  </div>
}

const cashTypes: Record<string, string> = { DIVIDEND: 'Дивиденд', COUPON: 'Купон', BOND_PRINCIPAL_CREDIT: 'Возврат номинала' }
function Calendar({ account }: { account: string }) {
  const [calendar, setCalendar] = useState<LedgerCalendar | null>(null)
  const [error, setError] = useState(false)
  useEffect(() => {
    const abort = new AbortController()
    request<LedgerCalendar>(`${endpoint(account)}/calendar`, { signal: abort.signal }).then(data => {
      if (!abort.signal.aborted) setCalendar(data)
    }).catch(() => { if (!abort.signal.aborted) setError(true) })
    return () => abort.abort()
  }, [account])
  if (error) return <p role="alert">Календарь журнала недоступен.</p>
  if (!calendar) return <p>Загрузка выплат…</p>
  return <>
    {calendar.status === 'partial_history' && <p>Показаны только подтверждённые движения. Полнота истории неизвестна.</p>}
    <h3>Зачислено</h3>
    {calendar.facts.length === 0 ? <p>Подтверждённых зачислений нет.</p> : <ul>{calendar.facts.map(item =>
      <li key={item.operationId}>{displayDate(item.cashDate)} · {cashTypes[item.cashType] ?? item.cashType} · {ledgerDecimal(item.amount, item.currency)}</li>)}</ul>}
    <h3>Объявления и право на выплаты</h3>
    {!calendar.announcementsAvailable && <p>Источник объявлений недоступен или неполон.</p>}
    {calendar.announcements.map((item, index) => <p key={`${item.ticker}:${item.declaredDate}:${index}`}>
      {item.ticker} · {item.kind === 'entitlement' ? 'Право подтверждено' : 'Объявление'} · выплата: {displayDate(item.paymentDate)}
      {' · '}дата реестра: {displayDate(item.recordDate)} · последняя покупка: {displayDate(item.lastBuyDate)}
      {' · '}{ledgerDecimal(item.amountPerShare, item.currency)} на бумагу. {ledgerReason(item.entitlementReason)}
    </p>)}
    <h3>Прогноз на 12 месяцев — оценка</h3>
    {calendar.forecast.length === 0 && <p>Нет пригодных входов для оценки.</p>}
    {calendar.forecast.map(item => <p key={item.ticker}>{item.ticker} · {displayDate(item.from)} – {displayDate(item.through)}
      {' · '}{ledgerDecimal(item.estimate, item.currency)}. {item.assumptions}</p>)}
  </>
}
