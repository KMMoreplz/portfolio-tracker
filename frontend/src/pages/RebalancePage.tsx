import { useEffect, useState, type FormEvent } from 'react'
import { Link } from 'react-router-dom'
import { ApiError, request } from '../api/client'
import { onBrokerConnectionsChanged } from '../api/brokerConnections'
import { moscowDateTimeText } from '../api/decimal'
import AccountSelector from '../components/AccountSelector'
import { useSelectedLedger } from '../SelectedLedger'
import {
  assetClassLabel,
  excludedFromSharesText,
  formatPercent,
  formatPp,
  formatRub,
  moscowTodayIso,
  previousTradingDateCandidate,
  rebalanceActionLabel,
  rebalanceQuery,
  rebalanceReasonLabel,
  rebalanceStatusLabel,
  rebalanceTargetPercentValid,
  SHARE_BASE_CAPTION,
  type RebalanceEvaluation,
  type RebalanceMode,
  type RebalanceTargetView,
} from '../api/rebalance'

function statusBadgeClass(status: RebalanceEvaluation['status']): string {
  switch (status) {
    case 'blocked':
      return 'badge badge-sell'
    case 'partial_alignment':
      return 'badge badge-cached'
    case 'action_required':
      return 'badge badge-dividend'
    case 'within_threshold':
    case 'no_action':
      return 'badge badge-buy'
  }
}

export default function RebalancePage() {
  const todayMoscow = moscowTodayIso()
  const { accounts, selected: accountId, selectedAccount, sourceKey, loaded: accountsLoaded, error: accountsError } = useSelectedLedger()

  const isBroker = selectedAccount?.mode === 'BROKER'

  const [equityInput, setEquityInput] = useState('60')
  const [bondInput, setBondInput] = useState('40')
  const [thresholdInput, setThresholdInput] = useState('5.00')
  const [minAmountInput, setMinAmountInput] = useState('1000.00')
  const [targetConfigured, setTargetConfigured] = useState<boolean | null>(null)
  const [targetSaving, setTargetSaving] = useState(false)
  const [targetSaveMsg, setTargetSaveMsg] = useState('')
  const [targetError, setTargetError] = useState('')

  const [mode, setMode] = useState<RebalanceMode>('CONTRIBUTION')
  const [asOf, setAsOf] = useState<string>(todayMoscow)
  const evaluationDate = isBroker ? undefined : asOf
  const [budgetRub, setBudgetRub] = useState('')
  const [ticker, setTicker] = useState('')
  const [isin, setIsin] = useState('')

  const [evaluation, setEvaluation] = useState<RebalanceEvaluation | null>(null)
  const [evalLoading, setEvalLoading] = useState(false)
  const [evalError, setEvalError] = useState('')
  const [reloadNonce, setReloadNonce] = useState(0)

  useEffect(() => onBrokerConnectionsChanged(() => setReloadNonce(n => n + 1)), [])

  useEffect(() => {
    if (!accountId) { setTargetConfigured(null); return }
    setTargetSaveMsg('')
    setTargetError('')
    const abort = new AbortController()
    request<RebalanceTargetView>(
      `/ledger-accounts/${encodeURIComponent(accountId)}/rebalance/target`,
      { signal: abort.signal },
    )
      .then(data => {
        if (abort.signal.aborted) return
        setTargetConfigured(data.configured)
        if (data.configured && data.equityPercent != null && data.bondPercent != null) {
          setEquityInput(String(data.equityPercent))
          setBondInput(String(data.bondPercent))
        } else {
          setEquityInput('60')
          setBondInput('40')
        }
        setThresholdInput(data.deviationThresholdPp != null ? String(data.deviationThresholdPp) : '5.00')
        setMinAmountInput(data.minAmountRub != null ? String(data.minAmountRub) : '1000.00')
      })
      .catch(error => {
        if (abort.signal.aborted) return
        setTargetError(error instanceof ApiError ? error.message : 'Не удалось загрузить правило ребалансировки.')
      })
    return () => abort.abort()
  }, [accountId, sourceKey])

  useEffect(() => {
    if (!accountId) { setEvaluation(null); setEvalLoading(false); return }
    setEvaluation(null)
    setEvalError('')
    setEvalLoading(true)
    const abort = new AbortController()
    const query = rebalanceQuery({ mode, asOf: evaluationDate, budgetRub, ticker: isBroker ? undefined : ticker, isin: isBroker ? undefined : isin })
    request<RebalanceEvaluation>(
      `/ledger-accounts/${encodeURIComponent(accountId)}/rebalance?${query}`,
      { signal: abort.signal },
    )
      .then(data => {
        if (abort.signal.aborted) return
        setEvaluation(data)
        setEvalLoading(false)
      })
      .catch(error => {
        if (abort.signal.aborted) return
        setEvalError(error instanceof ApiError ? error.message : 'Не удалось рассчитать ребалансировку.')
        setEvalLoading(false)
      })
    return () => abort.abort()
  }, [accountId, sourceKey, isBroker, mode, evaluationDate, budgetRub, ticker, isin, reloadNonce])

  function handleEquityChange(value: string) {
    setEquityInput(value)
    setTargetSaveMsg('')
    const parsed = Number(value)
    if (Number.isInteger(parsed) && parsed >= 0 && parsed <= 100) {
      setBondInput(String(100 - parsed))
    }
  }

  function handleBondChange(value: string) {
    setBondInput(value)
    setTargetSaveMsg('')
    const parsed = Number(value)
    if (Number.isInteger(parsed) && parsed >= 0 && parsed <= 100) {
      setEquityInput(String(100 - parsed))
    }
  }

  async function saveTarget(event: FormEvent) {
    event.preventDefault()
    if (!accountId) return
    setTargetSaveMsg('')
    setTargetError('')

    const equityPercent = Number(equityInput)
    const bondPercent = Number(bondInput)
    if (!rebalanceTargetPercentValid(equityPercent, bondPercent)) {
      setTargetError('Доли акций и облигаций должны быть целыми числами от 0 до 100 и в сумме давать 100%.')
      return
    }

    const thresholdVal = Number(thresholdInput.replace(',', '.'))
    const minAmountVal = Number(minAmountInput.replace(',', '.'))
    if (!Number.isFinite(thresholdVal) || thresholdVal < 0 || thresholdVal > 100) {
      setTargetError('Порог отклонения должен быть от 0 до 100 п.п.')
      return
    }
    if (!Number.isFinite(minAmountVal) || minAmountVal < 0) {
      setTargetError('Минимальная сумма операции должна быть не меньше 0 ₽.')
      return
    }

    setTargetSaving(true)
    try {
      const saved = await request<RebalanceTargetView>(
        `/ledger-accounts/${encodeURIComponent(accountId)}/rebalance/target`,
        {
          method: 'PUT',
          body: {
            equityPercent,
            bondPercent,
            deviationThresholdPp: thresholdVal,
            minAmountRub: minAmountVal,
          },
        },
      )
      setTargetConfigured(saved.configured)
      setThresholdInput(String(saved.deviationThresholdPp))
      setMinAmountInput(String(saved.minAmountRub))
      setTargetSaveMsg('Правило сохранено')
      setReloadNonce(n => n + 1)
    } catch (error) {
      setTargetError(error instanceof ApiError ? error.message : 'Не удалось сохранить правило.')
    } finally {
      setTargetSaving(false)
    }
  }

  function pickHeldInstrument(heldTicker: string, heldIsin: string | null) {
    setTicker(heldTicker)
    setIsin(heldIsin ?? '')
  }

  return (
    <div className="page rebalance-page">
      <div className="page-header">
        <div>
          <h1 className="page-title">Ребалансировка</h1>
          <p className="muted">
            Расчёт целевой структуры по классам активов в базовой валюте RUB (ИИС/брокерские и ручные журналы счетов).
          </p>
        </div>
      </div>
      <AccountSelector />

      {accountsError && (
        <div className="error-banner" role="alert">
          {accountsError}
        </div>
      )}

      {accountsLoaded && accounts.length === 0 && !accountsError && (
        <section className="card">
          <div className="empty-state">
            <p className="empty-state-title">Журналы счетов не найдены</p>
            <p className="empty-state-hint">
              Откройте счёт в журнале на дашборде или в настройках, чтобы задать правила ребалансировки.
            </p>
            <div className="page-actions">
              <Link className="btn btn-primary" to="/accounts">
                Перейти к счетам и журналу
              </Link>
              <Link className="btn" to="/">
                Перейти на дашборд
              </Link>
            </div>
          </div>
        </section>
      )}

      {accountId && (
        <div className="two-columns">
          <section className="card" aria-label="Целевая структура">
            <div className="rebalance-card-head">
              <h2 className="card-title">Целевые доли классов активов</h2>
              {targetConfigured === false && (
                <span className="badge badge-cached">Правило не задано</span>
              )}
              {targetConfigured === true && (
                <span className="badge badge-buy">Правило активно</span>
              )}
            </div>
            <p className="muted small">
              База расчёта долей: только стоимость акций и облигаций. Свободные денежные средства учитываются отдельно и не входят в 100%.
              Изменение правила не затрагивает журнал операций и не выставляет поручения брокеру.
            </p>

            <form onSubmit={saveTarget} className="rebalance-form">
              <div className="form-row">
                <label className="field">
                  <span className="field-label">Акции, %</span>
                  <input
                    type="number"
                    min={0}
                    max={100}
                    step={1}
                    value={equityInput}
                    onChange={e => handleEquityChange(e.target.value)}
                    required
                  />
                </label>
                <label className="field">
                  <span className="field-label">Облигации, %</span>
                  <input
                    type="number"
                    min={0}
                    max={100}
                    step={1}
                    value={bondInput}
                    onChange={e => handleBondChange(e.target.value)}
                    required
                  />
                </label>
              </div>
              <div className="form-row">
                <label className="field">
                  <span className="field-label">Порог отклонения, п.п.</span>
                  <input
                    type="number"
                    min={0}
                    max={100}
                    step="0.01"
                    value={thresholdInput}
                    onChange={e => {
                      setThresholdInput(e.target.value)
                      setTargetSaveMsg('')
                    }}
                    required
                  />
                </label>
                <label className="field">
                  <span className="field-label">Мин. сумма операции, ₽</span>
                  <input
                    type="number"
                    min={0}
                    step="0.01"
                    value={minAmountInput}
                    onChange={e => {
                      setMinAmountInput(e.target.value)
                      setTargetSaveMsg('')
                    }}
                    required
                  />
                </label>
              </div>

              {targetError && (
                <p className="field-error" role="alert">
                  {targetError}
                </p>
              )}

              <div className="form-actions">
                <button className="btn btn-primary" type="submit" disabled={targetSaving}>
                  {targetSaving ? 'Сохранение…' : 'Сохранить правило'}
                </button>
                {targetSaveMsg && (
                  <span className="save-ok" data-e7="target-saved">
                    {targetSaveMsg}
                  </span>
                )}
              </div>
            </form>
          </section>

          <section className="card" aria-label="Параметры расчёта">
            <h2 className="card-title">Параметры оценки</h2>
            <div className="rebalance-form">
              <label className="field">
                <span className="field-label">Режим ребалансировки</span>
                <select
                  aria-label="Режим ребалансировки"
                  value={mode}
                  onChange={e => setMode(e.target.value as RebalanceMode)}
                >
                  <option value="CONTRIBUTION">Долив без продаж (покупки)</option>
                  <option value="TRANSFER">Перенос между классами (с возможной продажей)</option>
                </select>
              </label>

              <div className="form-row">
                {!isBroker && <label className="field">
                  <span className="field-label">Дата оценки (Москва)</span>
                  <input
                    type="date"
                    max={todayMoscow}
                    value={asOf}
                    onChange={e => e.target.value && setAsOf(e.target.value)}
                  />
                </label>}
                <label className="field">
                  <span className="field-label">
                    {mode === 'CONTRIBUTION' ? 'Бюджет пополнения, ₽' : 'Доп. пополнение, ₽'}
                  </span>
                  <input
                    type="number"
                    min={0}
                    step="0.01"
                    placeholder={mode === 'CONTRIBUTION' ? 'По умолчанию свободный остаток' : '0.00'}
                    value={budgetRub}
                    onChange={e => setBudgetRub(e.target.value)}
                  />
                  <span className="field-hint">
                    {mode === 'CONTRIBUTION'
                      ? 'Если пусто, берётся подтверждённый свободный остаток.'
                      : 'По умолчанию чистый перенос (0 ₽ дополнительно).'}
                  </span>
                </label>
              </div>

              {isBroker ? <p className="muted small">Для текущего состава расчёт выполняется по классам, без оценки в лотах.</p> : <div className="form-row">
                <label className="field">
                  <span className="field-label">Бумага для пересчёта в лоты (опционально)</span>
                  <input
                    type="text"
                    placeholder="Например, SBER или SU26238RMFS4"
                    value={ticker}
                    onChange={e => setTicker(e.target.value)}
                  />
                </label>
                <label className="field">
                  <span className="field-label">ISIN бумаги (опционально)</span>
                  <input
                    type="text"
                    placeholder="RU0009029540"
                    value={isin}
                    onChange={e => setIsin(e.target.value)}
                  />
                </label>
              </div>}

              {!isBroker && evaluation && evaluation.holdings.length > 0 && (
                <div className="rebalance-chips">
                  <span className="small muted">Позиции счёта:</span>
                  {evaluation.holdings.map(h => (
                    <button
                      key={`${h.sourceInstrumentId ?? h.instrumentId}-${h.ticker}`}
                      type="button"
                      className="btn btn-small"
                      onClick={() => pickHeldInstrument(h.ticker, h.isin)}
                    >
                      {h.ticker}
                    </button>
                  ))}
                  {ticker && (
                    <button
                      type="button"
                      className="btn btn-small btn-ghost"
                      onClick={() => {
                        setTicker('')
                        setIsin('')
                      }}
                    >
                      Сбросить тикер
                    </button>
                  )}
                </div>
              )}
            </div>
          </section>
        </div>
      )}

      {evalError && (
        <div className="error-banner" role="alert">
          {evalError}
        </div>
      )}

      {evalLoading && !evaluation && (
        <section className="card">
          <p className="muted">Выполняется оценка позиций и расчёт ребалансировки…</p>
        </section>
      )}

      {evaluation && (
        <>
          {selectedAccount?.mode === 'BROKER' && <p className="muted">Расчёт по текущему составу брокера{evaluation.snapshotAt ? ` на ${moscowDateTimeText(evaluation.snapshotAt)}` : ''}. Он не зависит от запусков загрузки истории.</p>}
          <section className="stats-grid" aria-label="Сводка оценки">
            <div className="stat-card">
              <div className="stat-label">Статус</div>
              <div className="stat-sub rebalance-status-row" data-e7="status">
                <span className={statusBadgeClass(evaluation.status)}>
                  {rebalanceStatusLabel(evaluation.status)}
                </span>
              </div>
            </div>
            <div className="stat-card">
              <div className="stat-label">{evaluation.accountMode === 'BROKER' ? 'Ценные бумаги' : 'Ценные бумаги (100% долей)'}</div>
              <div className="stat-value" data-e7="securities-value">
                {formatRub(evaluation.securitiesValueRub)}
              </div>
              <div className="small muted">
                Акции: {formatRub(evaluation.equityValueRub)} · Облигации: {formatRub(evaluation.bondValueRub)}
                {evaluation.accountMode === 'BROKER' && evaluation.fundsValueRub != null && <> · Фонды: {formatRub(evaluation.fundsValueRub)}</>}
              </div>
              <div className="small muted" data-e7="share-base">
                База долей (акции + облигации): {formatRub(evaluation.shareBaseRub ?? evaluation.securitiesValueRub)}
              </div>
            </div>
            <div className="stat-card">
              <div className="stat-label">Свободные средства</div>
              <div className="stat-value" data-e7="free-cash">
                {formatRub(evaluation.freeCashRub)}
              </div>
              <div className="small muted">
                {evaluation.budgetFromFreeCash && evaluation.effectiveBudgetRub != null
                  ? `Использовано как бюджет: ${formatRub(evaluation.effectiveBudgetRub)}`
                  : 'Не входят в расчёт долей'}
              </div>
            </div>
            <div className="stat-card">
              <div className="stat-label">Итого счёт на дату</div>
              <div className="stat-value" data-e7="total-value">
                {formatRub(evaluation.totalAccountValueRub)}
              </div>
              <div className="small muted">
                {evaluation.asOf} · {evaluation.currency}
              </div>
            </div>
          </section>

          {evaluation.accountMode === 'BROKER' && evaluation.classes.length === 0 && (
            <p className="muted" data-e7="share-base-caption">
              {SHARE_BASE_CAPTION}
              {excludedFromSharesText(evaluation.fundsValueRub) && <> · {excludedFromSharesText(evaluation.fundsValueRub)}</>}
            </p>
          )}

          {evaluation.status === 'blocked' && (
            <section className="card" aria-label="Причина блокировки">
              <div className="error-banner" data-e7="blocked-reason">
                <div>
                  <strong>Расчёт заблокирован:</strong>{' '}
                  {rebalanceReasonLabel(evaluation.reason)}
                </div>
                {evaluation.reason === 'missing_close' && (
                  <button
                    type="button"
                    className="btn btn-small"
                    onClick={() => setAsOf(previousTradingDateCandidate(evaluation.asOf))}
                  >
                    Проверить прошлый рабочий день
                  </button>
                )}
              </div>
            </section>
          )}

          {evaluation.warnings.length > 0 && (
            <section className="warning-banner" data-e7="warnings" aria-label="Предупреждения">
              <ul className="rebalance-warning-list">
                {evaluation.warnings.map((w, idx) => (
                  <li key={idx}>{w}</li>
                ))}
              </ul>
            </section>
          )}

          {evaluation.classes.length > 0 && (
            <section className="card" aria-label="Классы и рекомендации">
              <h2 className="card-title">{evaluation.status === 'blocked' ? 'Текущая структура' : 'Рекомендации по классам активов'}</h2>
              {evaluation.reason && !evaluation.actionNeeded && (
                <p className="muted" data-e7="status-reason">
                  {rebalanceReasonLabel(evaluation.reason)}
                </p>
              )}
              <p className="muted" data-e7="share-base-caption">
                {SHARE_BASE_CAPTION}
                {excludedFromSharesText(evaluation.fundsValueRub) && <> · {excludedFromSharesText(evaluation.fundsValueRub)}</>}
              </p>
              <div className="table-wrap">
                <table className="data-table">
                  <thead>
                    <tr>
                      <th>Класс активов</th>
                      <th className="num">Стоимость</th>
                      <th className="num">Факт</th>
                      <th className="num">Цель</th>
                      <th className="num">Отклонение</th>
                      <th>Действие</th>
                      <th className="num">Сумма</th>
                      <th className="num">После сделки</th>
                    </tr>
                  </thead>
                  <tbody>
                    {evaluation.classes.map(cls => {
                      const rec = evaluation.recommendations.find(r => r.assetClass === cls.assetClass)
                      const actionBadge =
                        rec?.action === 'BUY'
                          ? 'badge badge-buy'
                          : rec?.action === 'SELL'
                            ? 'badge badge-sell'
                            : 'badge'
                      return (
                        <tr key={cls.assetClass}>
                          <td>{assetClassLabel(cls.assetClass)}</td>
                          <td className="num">{formatRub(cls.valueRub)}</td>
                          <td className="num">{formatPercent(cls.currentSharePercent)}</td>
                          <td className="num">
                            {cls.targetSharePercent != null ? `${cls.targetSharePercent}%` : '—'}
                          </td>
                          <td className="num">{formatPp(cls.deviationPp)}</td>
                          <td>
                            <span className={actionBadge}>{rec ? rebalanceActionLabel(rec.action) : '—'}</span>
                          </td>
                          <td className="num">{formatRub(rec?.amountRub ?? null)}</td>
                          <td className="num">{formatPercent(cls.projectedSharePercent)}</td>
                        </tr>
                      )
                    })}
                  </tbody>
                </table>
              </div>
            </section>
          )}

          {evaluation.instrumentEstimate && (
            <section className="card" aria-label="Расчёт лотов по бумаге" data-e7="lot-estimate">
              <h2 className="card-title">
                Оценка в лотах: {evaluation.instrumentEstimate.ticker}
              </h2>
              {!evaluation.instrumentEstimate.confirmed ? (
                <div className="warning-banner">
                  Лоты не рассчитаны ({evaluation.instrumentEstimate.reason}):{' '}
                  {rebalanceReasonLabel(evaluation.instrumentEstimate.reason)}
                </div>
              ) : (
                <dl className="rebalance-kv-grid">
                  <div>
                    <dt>Бумага / ISIN</dt>
                    <dd>
                      {evaluation.instrumentEstimate.ticker} · {evaluation.instrumentEstimate.isin ?? '—'} (
                      {assetClassLabel(evaluation.instrumentEstimate.assetClass)})
                    </dd>
                  </div>
                  <div>
                    <dt>Действие</dt>
                    <dd>{rebalanceActionLabel(evaluation.instrumentEstimate.action)}</dd>
                  </div>
                  <div>
                    <dt>Лотность (подтверждённая)</dt>
                    <dd>{evaluation.instrumentEstimate.lotSize} шт./лот</dd>
                  </div>
                  <div>
                    <dt>Цена за единицу / за лот</dt>
                    <dd>
                      {formatRub(evaluation.instrumentEstimate.unitPriceRub)} /{' '}
                      {formatRub(evaluation.instrumentEstimate.lotCostRub)}
                    </dd>
                  </div>
                  <div>
                    <dt>Рекомендуемый объём</dt>
                    <dd>
                      <strong>
                        {evaluation.instrumentEstimate.lots} лот. ({evaluation.instrumentEstimate.quantity} шт.)
                      </strong>{' '}
                      = {formatRub(evaluation.instrumentEstimate.estimatedAmountRub)}
                    </dd>
                  </div>
                  <div>
                    <dt>Нераспределённый остаток</dt>
                    <dd>
                      {formatRub(evaluation.instrumentEstimate.unallocatedRub)}
                      {evaluation.instrumentEstimate.cappedByHolding &&
                        ` (продажа ограничена остатком в позиции: ${evaluation.instrumentEstimate.heldQuantity} шт.)`}
                    </dd>
                  </div>
                </dl>
              )}
            </section>
          )}

          {evaluation.holdings.length > 0 && (
            <section className="card" aria-label="Позиции на дату оценки">
              <h2 className="card-title">{selectedAccount?.mode === 'BROKER' ? 'Текущие позиции брокера' : `Позиции счёта на ${evaluation.asOf}`}</h2>
              <div className="table-wrap">
                <table className="data-table">
                  <thead>
                    <tr>
                      <th>Тикер</th>
                      <th>ISIN</th>
                      <th>Класс</th>
                      <th className="num">Количество</th>
                      <th>Валюта</th>
                      <th className="num">Оценка, ₽</th>
                    </tr>
                  </thead>
                  <tbody>
                    {evaluation.holdings.map(h => (
                      <tr key={`${h.instrumentId ?? h.sourceInstrumentId ?? 'local'}-${h.ticker}`}>
                        <td>
                          <Link className="ticker-link" to={`/security/${encodeURIComponent(h.ticker)}`}>
                            {h.ticker}
                          </Link>
                          {h.instrumentName && <div className="muted small">{h.instrumentName}</div>}
                        </td>
                        <td>{h.isin ?? '—'}</td>
                        <td>{assetClassLabel(h.assetClass)}</td>
                        <td className="num">{h.quantity}</td>
                        <td>{h.tradingCurrency ?? '—'}</td>
                        <td className="num">{formatRub(h.valueRub)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
            </section>
          )}
        </>
      )}
    </div>
  )
}
