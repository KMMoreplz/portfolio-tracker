import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react'
import { Link, useNavigate, useParams } from 'react-router-dom'
import { ApiError, request } from '../api/client'
import { formatDate, formatDateTime } from '../api/format'
import {
  adjustLedgerPosition,
  cancelManualTradeRevision,
  createManualLedgerAccount,
  createManualLedgerOperation,
  getLedgerAccountConflicts,
  getLedgerAccountOperations,
  getLedgerAccountOverview,
  resolveLedgerConflict,
  type ConflictsView,
  type LedgerAccountOverview,
  type LedgerOperationItem,
} from '../api/ledgerAccounts'
import type { LedgerAccount } from '../api/ledgerAnalytics'
import { rebalanceReasonLabel } from '../api/rebalance'
import type { Security } from '../api/types'
import ErrorBanner from '../components/ErrorBanner'
import { useSelectedLedger } from '../SelectedLedger'

const OP_LABELS: Record<string, string> = {
  DEPOSIT: 'Пополнение',
  WITHDRAWAL: 'Списание',
  BUY: 'Покупка',
  SELL: 'Продажа',
  DIVIDEND: 'Дивиденд',
  COUPON: 'Купон',
  ACCOUNT_FEE: 'Комиссия счёта',
  TAX_PAYMENT: 'Налог',
  TAX_REFUND: 'Возврат налога',
  OPENING: 'Начальный остаток',
  FX_EXCHANGE: 'Обмен валюты',
  BOND_EVENT: 'Операция с облигацией',
  BOND_PRINCIPAL_CREDIT: 'Погашение номинала',
}

const QTY_STATUS_LABELS: Record<string, string> = {
  ESTABLISHED: 'Подтверждён',
  PARTIAL_HISTORY: 'История неполна',
  BEFORE_OPENING: 'До открытия',
  CONFLICT: 'Конфликт факта',
}

const CONFLICT_STATUS_LABELS: Record<string, string> = {
  CONFLICT: 'Конфликт сопоставления',
  PARTIAL: 'Неполное подтверждение',
  UNSUPPORTED: 'Неподдерживаемая операция',
}

const MODE_LABEL = (mode: string) => (mode === 'MANUAL' ? 'Ручной' : 'Брокерский')

export default function AccountsPage() {
  const { accountId: paramId } = useParams<{ accountId?: string }>()
  const navigate = useNavigate()
  const { select: rememberAccount } = useSelectedLedger()

  const [accounts, setAccounts] = useState<LedgerAccount[]>([])
  const [selectedId, setSelectedId] = useState('')
  const currentId = useRef('')
  const listVersion = useRef(0)
  const routeId = useRef(paramId)
  routeId.current = paramId
  const [overview, setOverview] = useState<LedgerAccountOverview | null>(null)
  const [operations, setOperations] = useState<LedgerOperationItem[]>([])
  const [conflicts, setConflicts] = useState<ConflictsView | null>(null)
  const [securities, setSecurities] = useState<Security[]>([])
  const [loadingList, setLoadingList] = useState(true)
  const [loadingAccount, setLoadingAccount] = useState(false)
  const [creatingAccount, setCreatingAccount] = useState(false)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')

  // Ручная операция
  const [opKind, setOpKind] = useState('DEPOSIT')
  const [opDate, setOpDate] = useState(() => new Date().toISOString().slice(0, 10))
  const [opCurrency, setOpCurrency] = useState('RUB')
  const [opTicker, setOpTicker] = useState('')
  const [opName, setOpName] = useState('')
  const [opQuantity, setOpQuantity] = useState('')
  const [opPrice, setOpPrice] = useState('')
  const [opAmount, setOpAmount] = useState('')
  const [opFee, setOpFee] = useState('')
  const [opProvenance, setOpProvenance] = useState('Подтверждено владельцем счёта')
  const [submittingOp, setSubmittingOp] = useState(false)

  // Разрешение конфликта и корректировка позиции
  const [resolveTarget, setResolveTarget] = useState<Record<string, { operationId: string; basis: string }>>({})
  const [resolvingId, setResolvingId] = useState('')
  const [adjInstId, setAdjInstId] = useState<number | null>(null)
  const [adjOpId, setAdjOpId] = useState('')
  const [adjExpected, setAdjExpected] = useState('')
  const [adjQty, setAdjQty] = useState('')
  const [adjReason, setAdjReason] = useState('')
  const [adjProvenance, setAdjProvenance] = useState('')

  const loadAccounts = useCallback(async (preferredId?: string) => {
    const version = ++listVersion.current
    const route = paramId
    setLoadingList(true)
    try {
      const [list, sec] = await Promise.all([
        request<LedgerAccount[]>('/ledger-accounts'),
        request<Security[]>('/securities').catch(() => [] as Security[]),
      ])
      if (version !== listVersion.current || route !== routeId.current) return
      setAccounts(list)
      setSecurities(sec)
      const requested = preferredId ?? paramId
      const target = requested ? (list.some(a => a.accountId === requested) ? requested : '') : (list[0]?.accountId ?? '')
      if (requested && !target) setError('Запрошенный счёт недоступен. Выберите счёт явно.')
      currentId.current = target
      setSelectedId(target)
      if (target) rememberAccount(target)
    } catch (e: unknown) {
      if (version === listVersion.current && route === routeId.current) setError(e instanceof Error ? e.message : 'Не удалось загрузить список счетов журнала')
    } finally {
      if (version === listVersion.current && route === routeId.current) setLoadingList(false)
    }
  }, [paramId, rememberAccount])

  const loadAccountDetails = useCallback(async (id: string, signal?: AbortSignal) => {
    if (!id) {
      setOverview(null); setOperations([]); setConflicts(null)
      return
    }
    setLoadingAccount(true)
    try {
      const [ov, ops, conf] = await Promise.all([
        getLedgerAccountOverview(id, signal),
        getLedgerAccountOperations(id, signal),
        getLedgerAccountConflicts(id, signal),
      ])
      if (signal?.aborted || currentId.current !== id) return
      setOverview(ov)
      setOperations(ops)
      setConflicts(conf)
      setResolveTarget(prev => {
        const next = { ...prev }
        for (const d of conf.decisions) {
          if (!next[d.decisionId] && d.candidates.length > 0) {
            next[d.decisionId] = { operationId: d.candidates[0].operationId, basis: '' }
          }
        }
        return next
      })
    } catch (e: unknown) {
      if (!signal?.aborted && currentId.current === id) {
        setError(e instanceof Error ? e.message : 'Не удалось загрузить данные счёта')
      }
    } finally {
      if (!signal?.aborted && currentId.current === id) setLoadingAccount(false)
    }
  }, [])

  useEffect(() => {
    currentId.current = ''
    setSelectedId('')
    setOverview(null); setOperations([]); setConflicts(null)
    void loadAccounts(paramId)
    return () => { listVersion.current++ }
  }, [loadAccounts, paramId])

  useEffect(() => {
    setOverview(null); setOperations([]); setConflicts(null)
    if (!selectedId) return
    const abort = new AbortController()
    void loadAccountDetails(selectedId, abort.signal)
    return () => abort.abort()
  }, [selectedId, loadAccountDetails])

  function selectAccount(id: string) {
    listVersion.current++
    currentId.current = id
    setOverview(null); setOperations([]); setConflicts(null)
    if (id) rememberAccount(id)
    setSelectedId(id)
    setError('')
    setNotice('')
    navigate(id ? `/accounts/${encodeURIComponent(id)}` : '/accounts', { replace: true })
  }

  async function onCreateManualAccount() {
    if (creatingAccount) return
    setCreatingAccount(true)
    setError('')
    setNotice('')
    try {
      const created = await createManualLedgerAccount()
      setNotice(`Создан ручной счёт ${created.accountId.slice(0, 8)}`)
      await loadAccounts(created.accountId)
      navigate(`/accounts/${encodeURIComponent(created.accountId)}`)
    } catch (e: unknown) {
      setError(e instanceof Error ? e.message : 'Не удалось создать ручной счёт')
    } finally {
      setCreatingAccount(false)
    }
  }

  async function onSubmitManualOperation(event: FormEvent) {
    event.preventDefault()
    if (!selectedId || submittingOp) return
    setSubmittingOp(true)
    setError('')
    setNotice('')
    try {
      const needsTicker = opKind === 'BUY' || opKind === 'SELL' || opKind === 'COUPON' || opKind === 'OPENING'
      const trimmedTicker = opTicker.trim().toUpperCase()
      const res = await createManualLedgerOperation(selectedId, {
        kind: opKind,
        date: opDate,
        currency: opCurrency.trim().toUpperCase(),
        amount: opAmount.trim() || undefined,
        ticker: needsTicker || trimmedTicker ? trimmedTicker : undefined,
        instrumentName: opName.trim() || undefined,
        quantity: opQuantity.trim() || undefined,
        unitPrice: opPrice.trim() || undefined,
        feeAmount: opFee.trim() || undefined,
        provenance: opKind === 'OPENING' ? opProvenance.trim() : undefined,
      })
      if (currentId.current !== selectedId) return
      setNotice(`Операция ${res.operationId.slice(0, 8)} записана в журнал`)
      setOpAmount(''); setOpQuantity(''); setOpPrice(''); setOpFee('')
      await loadAccountDetails(selectedId)
    } catch (e: unknown) {
      setError(e instanceof ApiError || e instanceof Error ? e.message : 'Не удалось записать операцию')
    } finally {
      setSubmittingOp(false)
    }
  }

  async function onCancelRevision(op: LedgerOperationItem) {
    if (!selectedId) return
    const reason = window.prompt('Укажите причину отмены ручной сделки:', 'Ошибочная запись владельца')
    if (!reason || !reason.trim()) return
    setError('')
    setNotice('')
    try {
      await cancelManualTradeRevision(selectedId, op.rootOperationId, op.latestVersionId, reason.trim())
      if (currentId.current !== selectedId) return
      setNotice('Сделка отменена через новую ревизию журнала')
      await loadAccountDetails(selectedId)
    } catch (e: unknown) {
      setError(e instanceof Error ? e.message : 'Не удалось отменить сделку')
    }
  }

  async function onResolveConflict(decisionId: string) {
    if (!selectedId || resolvingId) return
    const form = resolveTarget[decisionId] ?? { operationId: '', basis: '' }
    if (!form.operationId || !form.basis.trim()) {
      setError('Для разрешения конфликта выберите операцию и укажите подтверждающее основание')
      return
    }
    setResolvingId(decisionId)
    setError('')
    setNotice('')
    try {
      const result = await resolveLedgerConflict(selectedId, decisionId, {
        operationId: form.operationId,
        basis: form.basis.trim(),
      })
      if (currentId.current !== selectedId) return
      setNotice(`Конфликт разрешён (${result.resolutionDecisionId.slice(0, 8)}), история пересчитана`)
      await loadAccountDetails(selectedId)
    } catch (e: unknown) {
      setError(e instanceof Error ? e.message : 'Не удалось разрешить конфликт')
    } finally {
      setResolvingId('')
    }
  }

  async function onSubmitAdjustment(event: FormEvent) {
    event.preventDefault()
    if (!selectedId || adjInstId == null) return
    setError('')
    setNotice('')
    try {
      await adjustLedgerPosition(selectedId, adjInstId, {
        operationId: adjOpId,
        expectedQuantity: adjExpected.trim(),
        quantity: adjQty.trim(),
        reason: adjReason.trim(),
        provenance: adjProvenance.trim(),
      })
      if (currentId.current !== selectedId) return
      setNotice('Корректировка количества сохранена отдельно от факта источника')
      setAdjInstId(null); setAdjExpected(''); setAdjQty(''); setAdjReason(''); setAdjProvenance('')
      await loadAccountDetails(selectedId)
    } catch (e: unknown) {
      setError(e instanceof Error ? e.message : 'Не удалось сохранить корректировку позиции')
    }
  }

  const showTradeFields = opKind === 'BUY' || opKind === 'SELL'
  const showOpeningFields = opKind === 'OPENING'
  const showTickerField = showTradeFields || showOpeningFields || opKind === 'COUPON' || opKind === 'DIVIDEND'

  return (
    <section className="page rebalance-page">
      <div className="page-header">
        <div>
          <h1 className="page-title">Счета и журнал операций</h1>
          <p className="muted">Единый журнал разделяет ручной ввод (MANUAL) и брокерские счета (BROKER).</p>
        </div>
        <button type="button" className="btn btn-primary" disabled={creatingAccount} onClick={onCreateManualAccount}>
          {creatingAccount ? 'Создаём…' : 'Создать ручной счёт'}
        </button>
      </div>

      {error && <ErrorBanner message={error} />}
      {notice && <p className="badge badge-buy" role="status">{notice}</p>}

      {loadingList ? (
        <div className="card">Загрузка счетов журнала…</div>
      ) : accounts.length === 0 ? (
        <div className="card">
          <p>Счетов в журнале пока нет. Создайте ручной счёт или подключите Т-Инвестиции в <Link to="/settings">Настройках</Link>.</p>
        </div>
      ) : (
        <>
          <div className="card">
            <div className="accounts-toolbar">
              <label className="field">
                <span className="field-label">Выбранный счёт</span>
                <select aria-label="Выбранный счёт" value={selectedId} onChange={e => selectAccount(e.target.value)}>
                  {!selectedId && <option value="">Выберите счёт</option>}
                  {accounts.map(acc => (
                    <option key={acc.accountId} value={acc.accountId}>
                      {MODE_LABEL(acc.mode)} · {acc.accountId.slice(0, 8)}
                    </option>
                  ))}
                </select>
              </label>
              {overview && (
                <div className="accounts-actions">
                  <Link className="btn btn-small" to={`/rebalance?accountId=${encodeURIComponent(overview.accountId)}`}>
                    Ребалансировка
                  </Link>
                  <Link className="btn btn-small" to="/calendar">Календарь выплат</Link>
                  {overview.mode === 'BROKER' && <Link className="btn btn-small" to="/settings">История Т-Инвестиций и подключение</Link>}
                </div>
              )}
            </div>

            {loadingAccount || !overview ? (
              <p className="muted">Обновление состояния счёта…</p>
            ) : (
              <div className="accounts-summary">
                <div className="summary-grid">
                  <div className="summary-item">
                    <span className="muted">Режим</span>
                    <strong>{overview.mode === 'MANUAL' ? 'MANUAL (ручной)' : 'BROKER (брокерский)'}</strong>
                  </div>
                  <div className="summary-item">
                    <span className="muted">Начало подтверждённой истории</span>
                    <strong>{overview.firstFactDay ? formatDate(overview.firstFactDay) : 'Нет подтверждённых фактов'}</strong>
                  </div>
                  <div className="summary-item">
                    <span className="muted">Операций</span>
                    <strong>{overview.operationsCount}</strong>
                  </div>
                  <div className="summary-item">
                    <span className="muted">Открытые конфликты</span>
                    <strong className={overview.openConflictsCount > 0 ? 'negative' : 'positive'}>
                      {overview.openConflictsCount}
                    </strong>
                  </div>
                </div>

                {overview.cash.length > 0 && (
                  <p className="muted">
                    Деньги: {overview.cash.map(c =>
                      `${c.confirmedTotal ?? c.knownSubtotal ?? 'Неизвестно'} ${c.currency} (${c.status === 'CONFIRMED_FACTS_ONLY' ? 'подтверждено' : c.status})`
                    ).join(' · ')}
                  </p>
                )}

                {overview.broker && (
                  <div className="alert-info">
                    <strong>Брокерский счёт:</strong> {overview.broker.broker} · {overview.broker.environment ?? '—'} ·{' '}
                    внешний ID {overview.broker.externalAccountRef ?? 'не привязан'}
                    {overview.broker.latestRun && (
                      <span>
                        {' '}· последний импорт: <strong>{overview.broker.latestRun.status}</strong> ({overview.broker.latestRun.reason})
                      </span>
                    )}
                    {overview.broker.reconciliation && (
                      <span>
                        {' '}· сверка: <strong>{overview.broker.reconciliation.status}</strong> (проверено {overview.broker.reconciliation.compared}, расхождений {overview.broker.reconciliation.mismatches})
                      </span>
                    )}
                    {overview.broker.rebalanceBlockedReason && (
                      <p className="negative">
                        Ребалансировка и итоговая оценка ограничены: {rebalanceReasonLabel(overview.broker.rebalanceBlockedReason)}
                      </p>
                    )}
                    <p className="muted">Прямое редактирование и добавление операций на счёте BROKER заблокировано; исходные факты брокера не перезаписываются.</p>
                  </div>
                )}
              </div>
            )}
          </div>

          {accounts.some(account => account.accountId === selectedId && account.mode === 'BROKER') && (
            <p>Это прежний финансовый журнал. <Link to={`/?broker=${encodeURIComponent(selectedId)}`}>Текущий состав</Link> и <Link to="/settings">история Т-Инвестиций</Link> показываются отдельно и не меняют его.</p>
          )}

          {overview?.mode === 'MANUAL' && (
            <section className="card" aria-label="Добавить ручную операцию">
              <h2 className="card-title">Добавить операцию (MANUAL)</h2>
              <form className="operation-form" onSubmit={onSubmitManualOperation}>
                <label className="field">
                  <span className="field-label">Тип</span>
                  <select aria-label="Тип операции" value={opKind} onChange={e => setOpKind(e.target.value)}>
                    <option value="DEPOSIT">Пополнение</option>
                    <option value="WITHDRAWAL">Списание</option>
                    <option value="BUY">Покупка</option>
                    <option value="SELL">Продажа</option>
                    <option value="DIVIDEND">Дивиденд</option>
                    <option value="COUPON">Купон</option>
                    <option value="ACCOUNT_FEE">Комиссия</option>
                    <option value="TAX_PAYMENT">Налог</option>
                    <option value="TAX_REFUND">Возврат налога</option>
                    <option value="OPENING">Начальный остаток</option>
                  </select>
                </label>
                <label className="field">
                  <span className="field-label">Дата</span>
                  <input aria-label="Дата операции" type="date" required value={opDate} onChange={e => setOpDate(e.target.value)} />
                </label>
                <label className="field">
                  <span className="field-label">Валюта</span>
                  <input aria-label="Валюта операции" type="text" required maxLength={3} value={opCurrency} onChange={e => setOpCurrency(e.target.value)} />
                </label>
                {showTickerField && (
                  <label className="field">
                    <span className="field-label">Тикер</span>
                    <input
                      aria-label="Тикер"
                      type="text"
                      list="ledger-securities-list"
                      required={showTradeFields || showOpeningFields || opKind === 'COUPON'}
                      placeholder="SBER"
                      value={opTicker}
                      onChange={e => setOpTicker(e.target.value)}
                    />
                  </label>
                )}
                {showTickerField && (
                  <label className="field">
                    <span className="field-label">Название бумаги (если новая)</span>
                    <input aria-label="Название бумаги" type="text" placeholder="Сбербанк" value={opName} onChange={e => setOpName(e.target.value)} />
                  </label>
                )}
                {(showTradeFields || showOpeningFields) && (
                  <label className="field">
                    <span className="field-label">Количество</span>
                    <input aria-label="Количество" type="text" required placeholder="10" value={opQuantity} onChange={e => setOpQuantity(e.target.value)} />
                  </label>
                )}
                {showTradeFields && (
                  <label className="field">
                    <span className="field-label">Цена за 1 шт.</span>
                    <input aria-label="Цена" type="text" required placeholder="300" value={opPrice} onChange={e => setOpPrice(e.target.value)} />
                  </label>
                )}
                <label className="field">
                  <span className="field-label">
                    {showOpeningFields ? 'Себестоимость (опционально)' : showTradeFields ? 'Денежный итог (опц.)' : 'Сумма'}
                  </span>
                  <input
                    aria-label="Сумма"
                    type="text"
                    required={!showTradeFields && !showOpeningFields}
                    placeholder="10000"
                    value={opAmount}
                    onChange={e => setOpAmount(e.target.value)}
                  />
                </label>
                {showTradeFields && (
                  <label className="field">
                    <span className="field-label">Комиссия (опц.)</span>
                    <input aria-label="Комиссия" type="text" placeholder="30" value={opFee} onChange={e => setOpFee(e.target.value)} />
                  </label>
                )}
                {showOpeningFields && (
                  <label className="field">
                    <span className="field-label">Подтверждение начального остатка</span>
                    <input aria-label="Основание" type="text" required value={opProvenance} onChange={e => setOpProvenance(e.target.value)} />
                  </label>
                )}
                <button type="submit" className="btn btn-primary" disabled={submittingOp}>
                  {submittingOp ? 'Сохраняем…' : 'Записать операцию'}
                </button>
              </form>
              <datalist id="ledger-securities-list">
                {securities.map(s => <option key={s.id} value={s.ticker}>{s.name}</option>)}
              </datalist>
            </section>
          )}

          {overview && overview.positions.length > 0 && (
            <section className="card" aria-label="Позиции счёта">
              <h2 className="card-title">Позиции счёта</h2>
              <table className="data-table">
                <thead>
                  <tr>
                    <th>Бумага</th>
                    <th>Статус количества</th>
                    <th>Количество</th>
                    <th>Корректировки</th>
                    <th>Действие</th>
                  </tr>
                </thead>
                <tbody>
                  {overview.positions.map(pos => (
                    <tr key={pos.instrumentId}>
                      <td>
                        <Link to={`/security/${encodeURIComponent(pos.ticker)}`}>{pos.ticker}</Link>
                        {pos.name && pos.name !== pos.ticker ? ` · ${pos.name}` : ''}
                      </td>
                      <td>
                        {QTY_STATUS_LABELS[pos.quantityStatus] ?? pos.quantityStatus}
                        {pos.incompletenessReason ? ` (${pos.incompletenessReason})` : ''}
                      </td>
                      <td>{pos.quantity ?? (pos.confirmedQuantity ? `${pos.confirmedQuantity} (неполный)` : 'Не установлено')}</td>
                      <td>{pos.activeAdjustmentsCount}</td>
                      <td>
                        <button
                          type="button"
                          className="btn btn-small"
                          onClick={() => {
                            const matching = operations.find(o => o.instrumentId === pos.instrumentId && !o.superseded)
                            setAdjInstId(pos.instrumentId)
                            setAdjOpId(matching?.id ?? pos.openingEventId ?? '')
                            setAdjExpected(pos.quantity ?? pos.confirmedQuantity ?? '')
                          }}
                        >
                          Корректировать позицию
                        </button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>

              {adjInstId != null && (
                <form className="operation-form" onSubmit={onSubmitAdjustment}>
                  <h3>Корректировка позиции без перезаписи источника</h3>
                  <label className="field">
                    <span className="field-label">Операция-основа</span>
                    <select required value={adjOpId} onChange={e => setAdjOpId(e.target.value)}>
                      <option value="">Выберите операцию</option>
                      {operations.filter(o => o.instrumentId === adjInstId && !o.superseded).map(o => (
                        <option key={o.id} value={o.id}>
                          {o.effectiveDate ?? '—'} · {OP_LABELS[o.kind] ?? o.kind} · {o.quantity ?? ''} шт.
                        </option>
                      ))}
                    </select>
                  </label>
                  <label className="field">
                    <span className="field-label">Ожидаемое кол-во факта</span>
                    <input required value={adjExpected} onChange={e => setAdjExpected(e.target.value)} />
                  </label>
                  <label className="field">
                    <span className="field-label">Скорректированное кол-во</span>
                    <input required value={adjQty} onChange={e => setAdjQty(e.target.value)} />
                  </label>
                  <label className="field">
                    <span className="field-label">Причина</span>
                    <input required value={adjReason} onChange={e => setAdjReason(e.target.value)} />
                  </label>
                  <label className="field">
                    <span className="field-label">Подтверждение / документ</span>
                    <input required value={adjProvenance} onChange={e => setAdjProvenance(e.target.value)} />
                  </label>
                  <button type="submit" className="btn btn-primary btn-small">Сохранить корректировку</button>
                  <button type="button" className="btn btn-small" onClick={() => setAdjInstId(null)}>Отмена</button>
                </form>
              )}
            </section>
          )}

          {conflicts && (overview?.mode === 'BROKER' || conflicts.decisions.length > 0 || conflicts.importConflicts.length > 0) && (
            <section className="card" aria-label="Конфликты">
              <h2 className="card-title">Конфликты ({conflicts.openCount})</h2>
              {conflicts.decisions.length === 0 && conflicts.importConflicts.length === 0 ? (
                <p className="muted">Открытых конфликтов и спорных оценок по счёту нет.</p>
              ) : (
                <div className="stack">
                  {conflicts.decisions.map(item => {
                    const form = resolveTarget[item.decisionId] ?? { operationId: item.candidates[0]?.operationId ?? '', basis: '' }
                    return (
                      <article key={item.decisionId} className="conflict-card" data-conflict-id={item.decisionId}>
                        <div className="conflict-head">
                          <strong>{CONFLICT_STATUS_LABELS[item.status] ?? item.status}</strong>
                          <span className={item.resolved ? 'badge badge-buy' : 'badge badge-sell'}>
                            {item.resolved ? 'Разрешён' : 'Открыт'}
                          </span>
                        </div>
                        <p>{item.affectedSummary}</p>
                        <p className="muted">Основание оценки: {item.basis}</p>
                        <p className="muted">
                          Наблюдение брокера: {item.observation.method} · счёт {item.observation.externalAccountRef}
                          {item.observation.sourceStatus ? ` · статус ${item.observation.sourceStatus}` : ''}
                          {item.observation.sourceTimeText ? ` · время ${item.observation.sourceTimeText}` : ''}
                          {item.observation.originalPaymentText
                            ? ` · платёж ${item.observation.originalPaymentText} ${item.observation.originalPaymentCurrency ?? ''}`
                            : ''}
                        </p>
                        {item.observation.externalRefs.length > 0 && (
                          <p className="muted">
                            Внешние ссылки: {item.observation.externalRefs.map(r => `${r.role}=${r.value}`).join(', ')}
                          </p>
                        )}
                        {item.resolved && item.resolution ? (
                          <p className="positive">
                            Разрешено владельцем ({formatDateTime(item.resolution.decidedAt)}): операция {item.resolution.operationId.slice(0, 8)} · «{item.resolution.basis}»
                          </p>
                        ) : item.resolvable ? (
                          <div className="conflict-resolve-form">
                            <label className="field">
                              <span className="field-label">Подтверждённая операция</span>
                              <select
                                aria-label={`Операция для конфликта ${item.decisionId}`}
                                value={form.operationId}
                                onChange={e => setResolveTarget(prev => ({
                                  ...prev,
                                  [item.decisionId]: { ...form, operationId: e.target.value },
                                }))}
                              >
                                <option value="">Выберите операцию</option>
                                {item.candidates.map(c => (
                                  <option key={c.operationId} value={c.operationId}>
                                    {c.effectiveDate ?? '—'} · {OP_LABELS[c.kind] ?? c.kind} · {c.ticker ?? c.currency ?? ''} {c.quantity ?? c.cashAmount ?? ''}
                                  </option>
                                ))}
                              </select>
                            </label>
                            <label className="field">
                              <span className="field-label">Подтверждающее основание</span>
                              <input
                                aria-label={`Основание для конфликта ${item.decisionId}`}
                                type="text"
                                placeholder="Например: отчёт брокера №..."
                                value={form.basis}
                                onChange={e => setResolveTarget(prev => ({
                                  ...prev,
                                  [item.decisionId]: { ...form, basis: e.target.value },
                                }))}
                              />
                            </label>
                            <button
                              type="button"
                              className="btn btn-primary btn-small"
                              disabled={resolvingId === item.decisionId}
                              onClick={() => void onResolveConflict(item.decisionId)}
                            >
                              {resolvingId === item.decisionId ? 'Применяем…' : 'Подтвердить разрешение'}
                            </button>
                          </div>
                        ) : (
                          <p className="muted">Спорный компонент принятой операции: используйте корректировку позиции или повторную сверку.</p>
                        )}
                      </article>
                    )
                  })}
                  {conflicts.importConflicts.map(ic => (
                    <article key={ic.digest} className="conflict-card">
                      <strong>Конфликт импорта ({ic.digest.slice(0, 8)})</strong>
                      <p className="muted">{ic.summary}</p>
                    </article>
                  ))}
                </div>
              )}
            </section>
          )}

          <section className="card" aria-label="Операции счёта">
            <h2 className="card-title">Операции журнала</h2>
            {operations.length === 0 ? (
              <p className="muted">Подтверждённых операций пока нет.</p>
            ) : (
              <table className="data-table">
                <thead>
                  <tr>
                    <th>Дата</th>
                    <th>Источник</th>
                    <th>Тип</th>
                    <th>Инструмент</th>
                    <th>Кол-во / Цена</th>
                    <th>Деньги</th>
                    <th>Состояние / Действия</th>
                  </tr>
                </thead>
                <tbody>
                  {operations.map(op => (
                    <tr key={op.id} className={op.superseded ? 'muted' : ''}>
                      <td>{op.effectiveDate ? formatDate(op.effectiveDate) : 'Дата не установлена'}</td>
                      <td>
                        <span className={`badge ${op.source === 'BROKER' ? 'badge-cached' : 'badge-buy'}`}>
                          {op.source}
                        </span>
                      </td>
                      <td>{OP_LABELS[op.kind] ?? op.kind}</td>
                      <td>{op.ticker ?? '—'}</td>
                      <td>
                        {op.quantity ? `${op.quantity} шт.` : '—'}
                        {op.unitPrice ? ` × ${op.unitPrice} ${op.priceCurrency ?? ''}` : ''}
                      </td>
                      <td>
                        {op.cashAmount ? `${op.cashAmount} ${op.cashCurrency ?? ''}` : '—'}
                        {op.feeAmount ? ` (комиссия ${op.feeAmount} ${op.feeCurrency ?? ''})` : ''}
                      </td>
                      <td>
                        {op.superseded ? 'Отменена / заменена' : op.disputed ? 'Спорный факт' : 'Активна'}
                        {overview?.mode === 'MANUAL' && op.source === 'MANUAL' && !op.superseded && (op.kind === 'BUY' || op.kind === 'SELL') && (
                          <>
                            {' '}
                            <button type="button" className="btn btn-small" onClick={() => void onCancelRevision(op)}>
                              Отменить (ревизия)
                            </button>
                          </>
                        )}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </section>
        </>
      )}
    </section>
  )
}
