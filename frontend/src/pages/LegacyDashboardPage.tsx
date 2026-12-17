import { useEffect, useState } from 'react'
import './dashboard-positions.css'
import { Link } from 'react-router-dom'
import {
  Line,
  LineChart,
  CartesianGrid,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from 'recharts'
import { request } from '../api/client'
import {
  formatDate,
  formatDateTime,
  formatMoney,
  formatPercent,
  formatQuantity,
} from '../api/format'
import type { HistoryGapReason, Metrics, ValueHistory } from '../api/types'
import CreatePortfolioForm from '../components/CreatePortfolioForm'
import EmptyState from '../components/EmptyState'
import ErrorBanner from '../components/ErrorBanner'
import McftrReferenceCard from './McftrReferenceCard'
import { usePortfolios } from '../portfolios/PortfoliosContext'

const HISTORY_DAYS = 30
const HISTORY_GAPS: Record<HistoryGapReason, string> = {
  HOLDING_UNVERIFIED: 'не подтверждён остаток',
  PRICE_UNAVAILABLE: 'нет цены на эту дату',
  VALUATION_FX_UNAVAILABLE: 'нет курса для оценки',
  CASH_FLOW_FX_UNAVAILABLE: 'нет курса на дату операции',
}

const amountIn = (amount: number | null, currency: string) =>
  amount == null ? '—' : `${formatMoney(amount)} ${currency}`

const signClass = (amount: number | null) =>
  amount == null ? '' : amount >= 0 ? 'positive' : 'negative'

/** Дашборд: показатели портфеля, график стоимости и таблица позиций. */
export default function DashboardPage() {
  const {
    portfolios,
    loading: listLoading,
    error: listError,
    selected,
    select,
    refresh,
  } = usePortfolios()

  const [search, setSearch] = useState({ portfolioId: null as number | null, text: '' })
  const [metrics, setMetrics] = useState<Metrics | null>(null)
  const [metricsPortfolioId, setMetricsPortfolioId] = useState<number | null>(null)
  const [history, setHistory] = useState<ValueHistory | null>(null)
  const [pageLoading, setPageLoading] = useState(false)
  const [pageError, setPageError] = useState<string | null>(null)

  const portfolioId = selected?.id ?? null
  const searchText = search.portfolioId === portfolioId ? search.text : ''
  const query = searchText.trim().toLowerCase()
  const visiblePositions = metrics?.positions.filter(position =>
    position.ticker.toLowerCase().includes(query) || (position.instrumentName?.toLowerCase().includes(query) ?? false),
  ) ?? []

  useEffect(() => {
    setSearch({ portfolioId, text: '' })
    if (portfolioId === null) {
      setMetrics(null)
      setHistory(null)
      return
    }
    let cancelled = false
    setPageLoading(true)
    setPageError(null)
    Promise.all([
      request<Metrics>(`/portfolios/${portfolioId}/metrics`),
      request<ValueHistory>(`/portfolios/${portfolioId}/value-history?days=${HISTORY_DAYS}`),
    ])
      .then(([nextMetrics, nextHistory]) => {
        if (!cancelled) {
          if (nextMetrics.portfolioId !== portfolioId) throw new Error('Показатели относятся к другому портфелю')
          setMetrics(nextMetrics)
          setMetricsPortfolioId(portfolioId)
          setHistory(nextHistory)
        }
      })
      .catch((e: unknown) => {
        if (!cancelled) {
          setPageError(e instanceof Error ? e.message : 'Не удалось загрузить показатели')
        }
      })
      .finally(() => {
        if (!cancelled) setPageLoading(false)
      })
    return () => {
      cancelled = true
    }
  }, [portfolioId])

  if (listLoading) {
    return <div className="page-loading">Загрузка портфелей…</div>
  }

  if (listError) {
    return <ErrorBanner message={listError} onRetry={() => void refresh()} />
  }

  if (portfolios.length === 0) {
    return (
      <section className="page">
        <div className="page-header"><h1 className="page-title">Прежние портфели</h1></div>
        <McftrReferenceCard />
        <div className="card">
          <h2 className="card-title">Портфелей пока нет</h2>
          <p className="muted">Создайте первый портфель, чтобы добавлять сделки и смотреть аналитику, или перейдите к счетам единого журнала.</p>
          <CreatePortfolioForm />
          <div style={{ marginTop: 10 }}>
            <Link className="btn btn-small" to="/accounts">Счета и журнал операций</Link>
          </div>
        </div>
      </section>
    )
  }

  return (
    <section className="page">
      <div className="page-header">
        <h1 className="page-title">Прежние портфели</h1>
        
        {portfolios.length > 1 && (
          <label className="portfolio-select">
            Портфель:
            <select
              value={portfolioId ?? ''}
              onChange={(event) => select(Number(event.target.value))}
            >
              {portfolios.map((portfolio) => (
                <option key={portfolio.id} value={portfolio.id}>
                  {portfolio.name}
                </option>
              ))}
            </select>
          </label>
        )}
        {portfolios.length === 1 && (
          <span className="portfolio-name">{selected?.name}</span>
        )}
      </div>

      <McftrReferenceCard />
      {pageLoading && <div className="page-loading">Загрузка показателей…</div>}
      {pageError && <ErrorBanner message={pageError} />}

      {!pageLoading && !pageError && metrics && metricsPortfolioId === portfolioId && (
        <>
          <div className="stats-grid">
            <div className="stat-card">
              <div className="stat-label">Стоимость портфеля</div>
              <div className="stat-value">
                {amountIn(metrics.totalValue, metrics.baseCurrency)}
              </div>
              {metrics.valuationStatus === 'STALE' && (
                <div className="muted small">По устаревшим котировкам</div>
              )}
              {metrics.valuationStatus === 'UNAVAILABLE' && (
                <div className="muted small">Неполная оценка: не хватает котировок или валютных курсов</div>
              )}
            </div>
            <div className="stat-card">
              <div className="stat-label">Результат (P&amp;L)</div>
              <div className={`stat-value ${signClass(metrics.profit)}`}>
                {amountIn(metrics.profit, metrics.baseCurrency)}
                {metrics.profitPercent != null && (
                  <span className="stat-sub"> {formatPercent(metrics.profitPercent)}</span>
                )}
              </div>
            </div>
            <div className="stat-card">
              <div className="stat-label">Вложено</div>
              <div className="stat-value">
                {amountIn(metrics.totalCost, metrics.baseCurrency)}
              </div>
              {metrics.totalCost == null && <div className="muted small">Историческая себестоимость в базовой валюте не подтверждена</div>}
            </div>
            <div className="stat-card">
              <div className="stat-label">Дивиденды получены</div>
              <div className="stat-value">
                {amountIn(metrics.dividendsReceived, metrics.baseCurrency)}
              </div>
            </div>
          </div>

          {metrics.positions.length === 0 && !history?.points.length ? (
            <div className="card">
              <EmptyState
                title="Портфель пуст"
                hint="Добавьте первую сделку — покупку, продажу или дивиденд."
                action={
                  <Link className="btn btn-primary" to="/transactions">
                    Перейти к сделкам
                  </Link>
                }
              />
            </div>
          ) : (
            <>
              <div className="card">
                <div className="card-header">
                  <h2 className="card-title">
                    Стоимость портфеля за {HISTORY_DAYS} дней
                  </h2>
                  {history?.points.some(point => point.gaps.length > 0) && (
                    <span className="muted">Разрывы: нет подтверждённых данных на отдельные даты</span>
                  )}
                </div>
                {history && history.points.length > 0 ? (
                  <>
                  <ResponsiveContainer width="100%" height={280}>
                    <LineChart data={history.points} margin={{ top: 8, right: 8, left: 0, bottom: 0 }}>
                      <CartesianGrid strokeDasharray="3 3" stroke="#e2e8f0" />
                      <XAxis dataKey="date" tickFormatter={formatDate} tick={{ fontSize: 12 }} />
                      <YAxis tick={{ fontSize: 12 }} width={70} />
                      <Tooltip
                        formatter={(value) => formatMoney(Number(value))}
                        labelFormatter={(label) => formatDate(String(label))}
                      />
                      <Line
                        type="monotone"
                        dataKey="totalValue"
                        connectNulls={false}
                        name="Стоимость"
                        stroke="#2563eb"
                        dot={{ r: 2 }}
                        strokeWidth={2}
                      />
                      <Line
                        type="monotone"
                        dataKey="invested"
                        connectNulls={false}
                        name="Вложено"
                        stroke="#16a34a"
                        dot={{ r: 2 }}
                        strokeWidth={2}
                      />
                    </LineChart>
                  </ResponsiveContainer>
                  {history.points.some(point => point.bondObservations.length > 0) && (
                    <p className="muted small">Облигации: денежные наблюдения внутри дня, не цены закрытия.</p>
                  )}
                  {history.points.some(point => point.gaps.length > 0) && (
                    <details className="muted small">
                      <summary>Даты и причины пропусков</summary>
                      <ul>
                        {history.points.filter(point => point.gaps.length > 0).map(point => (
                          <li key={point.date}>{formatDate(point.date)}: {point.gaps
                            .map(gap => `${gap.ticker} — ${HISTORY_GAPS[gap.reason]}`).join('; ')}</li>
                        ))}
                      </ul>
                    </details>
                  )}
                  </>
                ) : (
                  <p className="muted">Нет данных за период — сделок ещё не было.</p>
                )}
              </div>

              <div className="card">
                <h2 className="card-title">Позиции</h2>
                <div className="positions-search">
                  <label>Поиск по позициям
                    <input type="search" value={searchText} onChange={event => setSearch({ portfolioId, text: event.target.value })} />
                  </label>
                  <button type="button" className="btn" onClick={() => setSearch({ portfolioId, text: '' })}>Сбросить поиск</button>
                </div>
                {metrics.positions.length === 0
                  ? <p className="muted">Открытых позиций нет.</p>
                  : visiblePositions.length === 0 && <p role="status">По запросу позиции не найдены. Сбросьте поиск, чтобы показать все позиции.</p>}
                <div className="table-wrap">
                  <table className="data-table">
                    <thead>
                      <tr>
                        <th>Бумага</th>
                        <th className="num">Количество</th>
                        <th className="num">Ср. цена</th>
                        <th className="num">Текущая цена</th>
                        <th className="num">Стоимость</th>
                        <th className="num">Доля</th>
                        <th className="num">P&amp;L</th>
                      </tr>
                    </thead>
                    <tbody>
                      {visiblePositions.map((position) => (
                        <tr key={position.ticker}>
                          <td>
                            <Link to={`/security/${encodeURIComponent(position.ticker)}`} className="ticker-link">
                              {position.ticker}
                            </Link>
                            {' '}
                            <Link to={`/transactions?ticker=${encodeURIComponent(position.ticker.trim())}`}>
                              Сделки
                            </Link>
                            {position.instrumentName && (
                              <div className="muted small">{position.instrumentName}</div>
                            )}
                          </td>
                          <td className="num">{formatQuantity(position.quantity)}</td>
                          <td className="num">
                            {formatMoney(position.averagePrice)} {position.currency}
                          </td>
                          <td className="num">
                            {amountIn(position.currentPrice, position.currency)}
                            {position.priceStatus === 'UNAVAILABLE' && (
                              <div className="muted small">Нет котировки</div>
                            )}
                            {position.priceStatus === 'STALE' && (
                              <div className="muted small">Устарела · {formatDateTime(position.priceAsOf)}</div>
                            )}
                          </td>
                          <td className="num">
                            {amountIn(position.valueInBase, metrics.baseCurrency)}
                            {position.value != null && position.valueInBase == null && (
                              <div className="muted small">{amountIn(position.value, position.currency)} · нет курса</div>
                            )}
                          </td>
                          <td className="num">{formatPercent(position.weightPercent)}</td>
                          <td className={`num ${signClass(position.profit)}`}>
                            {amountIn(position.profit, metrics.baseCurrency)}
                            {position.profitPercent != null && (
                              <div className="small">{formatPercent(position.profitPercent)}</div>
                            )}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
                <p className="muted small">
                  Оценка выполнена {formatDateTime(metrics.calculatedAt)}.
                </p>
              </div>
            </>
          )}
        </>
      )}
    </section>
  )
}