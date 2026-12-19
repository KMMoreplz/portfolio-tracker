import { useEffect, useRef, useState } from 'react'
import {
  Bar, BarChart, CartesianGrid, Legend, Line, LineChart, ResponsiveContainer, Tooltip, XAxis, YAxis,
} from 'recharts'
import { ApiError, request } from '../api/client'
import { moscowDateTimeText } from '../api/decimal'
import {
  BROKER_PERIODS, brokerAnalyticsQuery, brokerAnnualRate, brokerChartPoints, brokerClassLabel,
  brokerComparisonPoints, brokerMoney, brokerPercent, brokerPercentagePoints, brokerPeriodLabel,
  brokerReasonLabel, brokerResultStatus, brokerYieldSummary, type BrokerAnalytics, type BrokerPeriod,
} from '../api/brokerAnalytics'

const storageKey = (account: string) => `broker-analytics-period:${account}`

function readPeriod(account: string): BrokerPeriod {
  try {
    const stored = sessionStorage.getItem(storageKey(account))
    return stored && (BROKER_PERIODS as string[]).includes(stored) ? stored as BrokerPeriod : 'MONTH'
  } catch {
    return 'MONTH'
  }
}

const rubTooltip = (value: unknown) => brokerMoney(typeof value === 'number' ? value.toFixed(2) : null)
// Подсказка доли: процент для координаты и точная сумма из DTO, без пересчёта в JS.
const shareTooltip = (value: unknown, _name: unknown, item: { payload?: { valueRub?: string | null } }) =>
  `${brokerPercent(typeof value === 'number' ? value.toFixed(2) : null)} · ${brokerMoney(item?.payload?.valueRub ?? null)}`

export type AnalyticsPanelState = { data: BrokerAnalytics | null; loading: boolean; error: string }

export default function BrokerAnalyticsPanel({ account, refreshToken = 0, onState }: {
  account: string
  refreshToken?: number
  onState?: (state: AnalyticsPanelState) => void
}) {
  const [period, setPeriod] = useState<BrokerPeriod>(() => readPeriod(account))
  const [data, setData] = useState<BrokerAnalytics | null>(null)
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const [attempt, setAttempt] = useState(0)
  const generation = useRef(0)
  const dataRef = useRef<BrokerAnalytics | null>(null)
  const onStateRef = useRef(onState)
  onStateRef.current = onState

  useEffect(() => {
    try { sessionStorage.setItem(storageKey(account), period) } catch { /* хранилище необязательно */ }
  }, [account, period])

  useEffect(() => {
    const controller = new AbortController()
    const current = ++generation.current
    setLoading(true)
    setError('')
    // Keep the previous snapshot of the same account/source visible while refreshing period data.
    onStateRef.current?.({ data: dataRef.current, loading: true, error: '' })
    request<BrokerAnalytics>(
      `/broker-connections/${encodeURIComponent(account)}/analytics?${brokerAnalyticsQuery(period)}`,
      { signal: controller.signal },
    ).then(result => {
      // Ответ устаревшего запроса не заменяет данные выбранного периода.
      if (generation.current === current && !controller.signal.aborted) {
        dataRef.current = result
        setData(result)
        setLoading(false)
        onStateRef.current?.({ data: result, loading: false, error: '' })
      }
    }).catch((failure: unknown) => {
      if (generation.current === current && !controller.signal.aborted) {
        const message = failure instanceof ApiError && (failure.status === 403 || failure.status === 404)
          ? 'Источник недоступен или доступ отозван.'
          : 'Не удалось загрузить аналитику брокерского счёта.'
        dataRef.current = null
        setData(null)
        setError(message)
        setLoading(false)
        onStateRef.current?.({ data: null, loading: false, error: message })
      }
    })
    return () => controller.abort()
  }, [account, period, attempt, refreshToken])

  return <section className="card" aria-label="Аналитика брокерского счёта">
    <h2 className="card-title">Аналитика брокерского счёта</h2>
    <p className="muted">
      Только сохранённая история выбранного источника Т-Инвестиций. Ручной журнал и другие источники не смешиваются.
    </p>
    <div className="rebalance-controls">
      <label htmlFor="broker-analytics-period">Период</label>
      <select
        id="broker-analytics-period"
        data-b12="period"
        value={period}
        onChange={event => setPeriod(event.target.value as BrokerPeriod)}
      >
        {BROKER_PERIODS.map(value => (
          <option key={value} value={value}>{brokerPeriodLabel(value)}</option>
        ))}
      </select>
      {loading && data && (
        <span className="muted small" role="status" data-b12="updating">Обновляем…</span>
      )}
      {data && <span className="muted small" data-b12="period-bounds">
        {data.from} — {data.to} · {data.zone} · {data.currency}
        {loading && data.period !== period && ` · показаны данные за «${brokerPeriodLabel(data.period as BrokerPeriod)}»`}
      </span>}
    </div>

    {loading && !data && <p className="muted">Загрузка аналитики…</p>}
    {error && <div className="error-banner" role="alert">
      <span>{error}</span>
      <button type="button" className="btn btn-small" onClick={() => setAttempt(value => value + 1)}>Повторить</button>
    </div>}
    {data && <div className={loading ? 'analytics-body is-updating' : 'analytics-body'} aria-busy={loading}>
      <Body data={data} />
    </div>}
  </section>
}

function Body({ data }: { data: BrokerAnalytics }) {
  const values = brokerChartPoints(data.valueSeries)
  const invested = brokerChartPoints(data.investedSeries)
  const profit = brokerChartPoints(data.profitSeries)
  const combined = values.map((point, index) => ({
    date: point.date,
    value: point.value,
    invested: invested[index]?.value ?? null,
  }))
  const comparison = brokerComparisonPoints(data.valueSeries, data.benchmark.points)
  const hasValues = values.some(point => point.value != null)
  const hasComparison = comparison.some(point => point.benchmark != null)
  const resultStatus = brokerResultStatus(data.result)
  const yieldSummary = brokerYieldSummary(data.xirr, data.benchmark, hasComparison)

  return <>
    {data.reasons.length > 0 && <p className="muted" data-b12="reasons">
      {data.reasons.map(brokerReasonLabel).join(' ')}
    </p>}

    <section className="stats-grid" aria-label="Сводка брокерского счёта">
      <div className="stat-card">
        <div className="stat-label">Стоимость сейчас</div>
        <div className="stat-value" data-b12="current-total">{brokerMoney(data.current.totalRub)}</div>
        <div className="small muted">
          {data.current.snapshotAt ? `Снимок ${moscowDateTimeText(data.current.snapshotAt)}` : 'Снимок недоступен'}
          {data.synchronizedAt ? ` · синхронизация ${moscowDateTimeText(data.synchronizedAt)}` : ''}
        </div>
      </div>
      <div className="stat-card">
        <div className="stat-label">Свободные деньги</div>
        <div className="stat-value" data-b12="free-cash">{brokerMoney(data.current.freeCashRub)}</div>
        <div className="small muted">Бумаги: {brokerMoney(data.current.securitiesRub)}</div>
      </div>
      <div className="stat-card">
        <div className="stat-label">Чистые вложения за период</div>
        <div className="stat-value" data-b12="net-invested">{brokerMoney(data.flows.netInvestedRub)}</div>
        <div className="small muted">
          Пополнения {brokerMoney(data.flows.depositsRub)} ({data.flows.depositsCount}) · выводы {brokerMoney(data.flows.withdrawalsRub)} ({data.flows.withdrawalsCount})
        </div>
      </div>
      <div className="stat-card" title={resultStatus.methodHint}>
        <div className="stat-label">Прибыль за период</div>
        <div className={resultStatus.profitAvailable ? 'stat-value' : 'stat-value is-unavailable'} data-b12="profit">
          {resultStatus.profitText}
        </div>
        <div className="small muted">{resultStatus.profitDetail}</div>
      </div>
      <div className="stat-card" title={resultStatus.methodHint}>
        <div className="stat-label">Изменение за день</div>
        <div className={resultStatus.dayAvailable ? 'stat-value' : 'stat-value is-unavailable'} data-b12="day-change">
          {resultStatus.dayText}
        </div>
        <div className="small muted">{resultStatus.dayDetail}</div>
      </div>
    </section>
    <details className="method-details">
      <summary className="muted small">Методика расчёта</summary>
      <p className="muted small">{resultStatus.methodHint} · {data.zone} · {data.currency}</p>
    </details>

    <section className="card" aria-label="Стоимость и накопленные вложения">
      <h3 className="card-title">Стоимость и накопленные чистые вложения, ₽</h3>
      {hasValues ? <div style={{ width: '100%', height: 260 }}>
        <ResponsiveContainer>
          <LineChart data={combined} margin={{ top: 8, right: 16, bottom: 8, left: 8 }}>
            <CartesianGrid strokeDasharray="3 3" />
            <XAxis dataKey="date" minTickGap={24} />
            <YAxis width={88} />
            <Tooltip formatter={rubTooltip} />
            <Legend />
            <Line type="monotone" dataKey="value" name="Стоимость" stroke="#2563eb" dot={false} connectNulls={false} />
            <Line type="monotone" dataKey="invested" name="Накопленные вложения" stroke="#16a34a" dot={false} connectNulls={false} />
          </LineChart>
        </ResponsiveContainer>
      </div> : <p className="muted" data-b12="value-empty">
        Исторические оценки недоступны{data.reasons.length ? '.' : ': нет подтверждённых цен.'}
      </p>}
      <p className="muted small">
        Входящий итог вложений до начала периода: {brokerMoney(data.flows.investedBeforeRub)} · поток за период: {brokerMoney(data.flows.investedInPeriodRub)}
      </p>
    </section>

    <section className="card" aria-label="Динамика прибыли">
      <h3 className="card-title">Прибыль от начала периода, ₽</h3>
      {profit.some(point => point.value != null) ? <div style={{ width: '100%', height: 240 }}>
        <ResponsiveContainer>
          <LineChart data={profit} margin={{ top: 8, right: 16, bottom: 8, left: 8 }}>
            <CartesianGrid strokeDasharray="3 3" />
            <XAxis dataKey="date" minTickGap={24} />
            <YAxis width={88} />
            <Tooltip formatter={rubTooltip} />
            <Legend />
            <Line type="monotone" dataKey="value" name="Прибыль" stroke="#9333ea" dot={false} connectNulls={false} />
          </LineChart>
        </ResponsiveContainer>
      </div> : <p className="muted">
        Прибыль по датам не рассчитана{data.reasons.length && data.result.reason && data.reasons.includes(data.result.reason)
          ? '.'
          : data.result.reason ? `: ${brokerReasonLabel(data.result.reason)}` : '.'}
      </p>}
    </section>

    <section className="card" aria-label="Текущая структура по бумагам">
      <h3 className="card-title">Текущая структура по бумагам</h3>
      <p className="muted small">База процентов — сумма подтверждённых оценок бумаг: {brokerMoney(data.structureBaseRub)}</p>
      {data.structure.length > 0 && <div data-b12="structure-chart" style={{ width: '100%', height: 220 }}>
        <ResponsiveContainer>
          <BarChart
            data={data.structure.map(item => ({
              label: item.ticker,
              share: item.sharePercent == null ? null : Number(item.sharePercent),
              valueRub: item.valueRub,
            }))}
            margin={{ top: 8, right: 16, bottom: 8, left: 8 }}
          >
            <CartesianGrid strokeDasharray="3 3" />
            <XAxis dataKey="label" />
            <YAxis width={56} unit="%" />
            <Tooltip formatter={shareTooltip} />
            <Legend />
            <Bar dataKey="share" name="Доля в бумагах, %" fill="#2563eb" />
          </BarChart>
        </ResponsiveContainer>
      </div>}
      <div className="table-wrap">
        <table className="data-table">
          <thead>
            <tr><th>Бумага</th><th>Класс</th><th className="num">Оценка, ₽</th><th className="num">Доля</th></tr>
          </thead>
          <tbody>
            {data.structure.map(item => (
              <tr key={`${item.ticker}-${item.assetClass}`} data-b12="structure-row">
                <td>{item.ticker}{item.name ? ` · ${item.name}` : ''}</td>
                <td>{brokerClassLabel(item.assetClass)}</td>
                <td className="num">{brokerMoney(item.valueRub)}</td>
                <td className="num">{brokerPercent(item.sharePercent)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>

    <section className="card" aria-label="Классы активов">
      <h3 className="card-title">Классы с фондами и деньгами</h3>
      <p className="muted small">База процентов — официальный итог счёта: {brokerMoney(data.classesBaseRub)}</p>
      {data.classes.length > 0 && <div data-b12="classes-chart" style={{ width: '100%', height: 220 }}>
        <ResponsiveContainer>
          <BarChart
            data={data.classes.map(item => ({
              label: brokerClassLabel(item.assetClass),
              share: item.sharePercent == null ? null : Number(item.sharePercent),
              valueRub: item.valueRub,
            }))}
            margin={{ top: 8, right: 16, bottom: 8, left: 8 }}
          >
            <CartesianGrid strokeDasharray="3 3" />
            <XAxis dataKey="label" />
            <YAxis width={56} unit="%" />
            <Tooltip formatter={shareTooltip} />
            <Legend />
            <Bar dataKey="share" name="Доля в итоге счёта, %" fill="#0ea5e9" />
          </BarChart>
        </ResponsiveContainer>
      </div>}
      <div className="table-wrap">
        <table className="data-table">
          <thead>
            <tr><th>Класс</th><th className="num">Сумма, ₽</th><th className="num">Доля</th><th>Примечание</th></tr>
          </thead>
          <tbody>
            {data.classes.map(item => (
              <tr key={item.assetClass} data-b12="class-row">
                <td>{brokerClassLabel(item.assetClass)}</td>
                <td className="num">{brokerMoney(item.valueRub)}</td>
                <td className="num">{brokerPercent(item.sharePercent)}</td>
                <td>{item.reason ? brokerReasonLabel(item.reason) : ''}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>

    <section className="card" aria-label="Выплаты по месяцам">
      <h3 className="card-title">Выплаты по месяцам, ₽</h3>
      {data.monthlyPayouts.length > 0 ? <div style={{ width: '100%', height: 240 }}>
        <ResponsiveContainer>
          <BarChart data={data.monthlyPayouts.map(month => ({
            month: month.month,
            dividends: Number(month.dividendsRub ?? '0'),
            coupons: Number(month.couponsRub ?? '0'),
          }))} margin={{ top: 8, right: 16, bottom: 8, left: 8 }}>
            <CartesianGrid strokeDasharray="3 3" />
            <XAxis dataKey="month" />
            <YAxis width={88} />
            <Tooltip formatter={rubTooltip} />
            <Legend />
            <Bar dataKey="dividends" name="Дивиденды" fill="#2563eb" />
            <Bar dataKey="coupons" name="Купоны" fill="#f59e0b" />
          </BarChart>
        </ResponsiveContainer>
      </div> : <p className="muted">В выбранном периоде выплат нет.</p>}
      <p className="muted small">
        Дивиденды {brokerMoney(data.payouts.dividendsRub)} ({data.payouts.dividendsCount}) · купоны {brokerMoney(data.payouts.couponsRub)} ({data.payouts.couponsCount}) ·
        налоги {brokerMoney(data.expenses.taxesRub)} ({data.expenses.taxesCount}) · комиссии {brokerMoney(data.expenses.commissionsRub)} ({data.expenses.commissionsCount})
      </p>
    </section>

    <section className="card" aria-label="XIRR и сравнение с MCFTR">
      <h3 className="card-title">Доходность: XIRR и MCFTR</h3>
      {yieldSummary.sharedReason && (
        <p className="muted" data-b12="yield-shared-reason">{yieldSummary.sharedReason}</p>
      )}
      <p className="muted small">
        XIRR портфеля ({data.xirr.from} — {data.xirr.through}, {data.xirr.method}):{' '}
        <strong data-b12="xirr">{data.xirr.annualRate != null ? brokerAnnualRate(data.xirr.annualRate) : 'Не рассчитано'}</strong>
        {yieldSummary.xirrNote ? ` · ${yieldSummary.xirrNote}` : ''}
      </p>
      <p className="muted small">
        Модель MCFTR с теми же внешними потоками ({data.benchmark.from} — {data.benchmark.through}):{' '}
        <strong data-b12="benchmark-rate">{data.benchmark.indexAnnualRate != null ? brokerAnnualRate(data.benchmark.indexAnnualRate) : 'Не рассчитано'}</strong>
        {data.benchmark.deltaPercentagePoints != null && (
          <> · разница <strong data-b12="benchmark-delta">{brokerPercentagePoints(data.benchmark.deltaPercentagePoints)}</strong></>
        )}
        {yieldSummary.benchmarkNote ? ` · ${yieldSummary.benchmarkNote}` : ''}
        {data.benchmark.suggestedFrom ? ` · доступный интервал ${data.benchmark.suggestedFrom} — ${data.benchmark.suggestedThrough}` : ''}
      </p>
      {hasComparison ? <div style={{ width: '100%', height: 260 }}>
        <ResponsiveContainer>
          <LineChart data={comparison} margin={{ top: 8, right: 16, bottom: 8, left: 8 }}>
            <CartesianGrid strokeDasharray="3 3" />
            <XAxis dataKey="date" minTickGap={24} />
            <YAxis width={88} />
            <Tooltip formatter={rubTooltip} />
            <Legend />
            <Line type="monotone" dataKey="portfolio" name="Портфель, ₽" stroke="#2563eb" dot={false} connectNulls={false} />
            <Line type="monotone" dataKey="benchmark" name="Модель MCFTR, ₽" stroke="#dc2626" dot={false} connectNulls={false} />
          </LineChart>
        </ResponsiveContainer>
      </div> : yieldSummary.chartNote && <p className="muted small">{yieldSummary.chartNote}</p>}
    </section>
  </>
}
