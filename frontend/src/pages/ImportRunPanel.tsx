import { useEffect, useRef, useState, type FormEvent } from 'react'
import { request, UNAUTHORIZED_EVENT } from '../api/client'

import { onBrokerConnectionsChanged, type ImportView } from '../api/brokerConnections'
import { moscowDateTimeText } from '../api/decimal'

type ImportRun = ImportView

const states: Record<string, string> = {
  idle: 'Синхронизация не запускалась', running: 'Синхронизация выполняется', partial: 'Загрузка остановлена; часть страниц сохранена',
  failed: 'Синхронизация остановлена', success: 'Синхронизация завершена',
}
const reasons: Record<string, string> = {
  retry_backoff: 'Связь временно недоступна. Повторим после паузы.', grant_closed: 'Допуск истёк или отозван. Уже сохранённые данные не удалены.',
  cursor_cycle: 'Брокер вернул повторяющийся курсор. Нужен новый запуск.',
  cursor_rejected: 'Курсор больше не принят. Нужен новый запуск.',
  balance_mismatch: 'Деньги или позиции расходятся с контрольным снимком.', cut_unproved: 'Не подтверждено, что сравниваются остатки на один момент.',
  balance_unproved: 'Не для всех остатков есть подтверждённое значение.', statement_conflict: 'Обнаружено противоречие в подтверждающих данных.',
  delivery_parked: 'Доставка остановилась после нескольких попыток.', delivery_conflict: 'Получены несовместимые данные одного запуска.',
  source_http: 'Источник не принял запрос. Проверьте подключение и период.', invalid_response: 'Источник вернул неподдерживаемый ответ.',
  evidence_unavailable: 'Не удалось проверить и сохранить часть ответов источника. Уже полученные записи доступны; можно запустить импорт снова.',
}

type Observation = {
  id: string; type: string | null; sourceStatus: string | null; sourceTime: string | null
  figi: string | null; paymentAmount: string | null; paymentCurrency: string | null; applied: boolean
}
type ObservationPage = { items: Observation[]; hasMore: boolean }
const observationsPerPage = 25
const operationNames: Record<string, string> = {
  OPERATION_TYPE_BUY: 'Покупка', OPERATION_TYPE_SELL: 'Продажа',
  OPERATION_TYPE_INPUT: 'Пополнение', OPERATION_TYPE_OUTPUT: 'Вывод',
  OPERATION_TYPE_DIVIDEND: 'Дивиденды', OPERATION_TYPE_COUPON: 'Купон',
  OPERATION_TYPE_BROKER_FEE: 'Комиссия брокера', OPERATION_TYPE_TAX: 'Налог',
}
const sourceStates: Record<string, string> = {
  OPERATION_STATE_EXECUTED: 'Исполнено', OPERATION_STATE_CANCELED: 'Отменено', OPERATION_STATE_PROGRESS: 'В процессе',
}

function ImportedObservations({ url, legacy = false, refreshKey }: { url: string; legacy?: boolean; refreshKey?: string | null }) {
  const [offset, setOffset] = useState<number | null>(null)
  const [retry, setRetry] = useState(0)
  const [page, setPage] = useState<ObservationPage>()
  const [error, setError] = useState(false)

  useEffect(() => {
    if (offset === null) return
    const controller = new AbortController()
    setPage(undefined); setError(false)
    const abort = () => controller.abort()
    window.addEventListener(UNAUTHORIZED_EVENT, abort)
    request<ObservationPage>(`${url}?offset=${offset}&limit=${observationsPerPage}`, { signal: controller.signal })
      .then(result => { if (!controller.signal.aborted) setPage(result) })
      .catch(() => { if (!controller.signal.aborted) setError(true) })
    return () => { abort(); window.removeEventListener(UNAUTHORIZED_EVENT, abort) }
  }, [url, offset, retry, refreshKey])

  function show(next: number | null) {
    setPage(undefined); setError(false); setOffset(next)
  }

  return <div>
    <button type="button" className="btn" aria-expanded={offset !== null} onClick={() => show(offset === null ? 0 : null)}>
      {offset === null ? (legacy ? 'Посмотреть прежние наблюдения' : 'Посмотреть данные брокера') : (legacy ? 'Скрыть прежние наблюдения' : 'Скрыть данные брокера')}
    </button>
    {offset !== null && <>
      <p className="muted">Это сведения из API, а не проводки. Время и сумма указаны как у брокера; время записи может отличаться от даты проводки.</p>
      {error ? <><p role="alert">Не удалось загрузить сохранённые записи.</p>
        <button type="button" className="btn" onClick={() => { setError(false); setRetry(value => value + 1) }}>Повторить загрузку списка</button></>
        : !page ? <p role="status">Загрузка записей…</p> : page.items.length === 0 ? <p>На этой странице записей нет.</p> :
          <div className="table-wrap"><table className="data-table" aria-label="Загруженные данные брокера">
            <thead><tr><th>Время по API</th><th>Тип</th><th>FIGI</th><th>Сумма по API</th><th>Статус у брокера</th>{legacy && <th>В журнале</th>}</tr></thead>
            <tbody>{page.items.map(row => <tr key={row.id}>
              <td>{row.sourceTime ?? '—'}</td><td>{row.type ? operationNames[row.type] ?? row.type : '—'}</td>
              <td>{row.figi ?? '—'}</td><td>{row.paymentAmount === null ? '—' : `${row.paymentAmount} ${row.paymentCurrency ?? ''}`}</td>
              <td>{row.sourceStatus ? sourceStates[row.sourceStatus] ?? row.sourceStatus : '—'}</td>
              {legacy && <td>{row.applied ? 'Применено' : 'Не проведено'}</td>}
            </tr>)}</tbody>
          </table></div>}
      {page && <div>
        <button type="button" className="btn" disabled={offset === 0} onClick={() => show(offset - observationsPerPage)}>Предыдущая страница</button>{' '}
        <button type="button" className="btn" disabled={!page.hasMore} onClick={() => show(offset + observationsPerPage)}>Следующая страница</button>
      </div>}
    </>}
  </div>
}

export function LegacyObservations({ account }: { account: string }) {
  return <section className="field" aria-label="Прежние наблюдения">
    <h3>Прежние наблюдения</h3>
    <p className="muted">Отдельно от истории текущего источника. Связь с выбранным у брокера счётом не устанавливается автоматически.</p>
    <ImportedObservations legacy url={`/broker-connections/${account}/legacy-history`} />
  </section>
}

export default function ImportRunPanel({ account, selection, showHistory = true, onChange }: {
  account: string; selection?: string | null; showHistory?: boolean; onChange?: (run: ImportView | null) => void;
}) {
  const base = `/broker-connections/${account}/imports`
  const [run, setRun] = useState<ImportRun>()
  const [from, setFrom] = useState('')
  const [to, setTo] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [paused, setPaused] = useState(false)
  const [reload, setReload] = useState(0)
  const life = useRef<AbortController | null>(null)

  useEffect(() => { onChange?.(run ?? null) }, [run, onChange])
  useEffect(() => onBrokerConnectionsChanged(() => setReload(value => value + 1)), [])
  useEffect(() => {
    const ctrl = new AbortController()
    life.current = ctrl
    const forget = () => ctrl.abort()
    window.addEventListener(UNAUTHORIZED_EVENT, forget)
    return () => { ctrl.abort(); window.removeEventListener(UNAUTHORIZED_EVENT, forget) }
  }, [base])
  useEffect(() => {
    const ctrl = new AbortController()
    request<ImportRun>(base, { signal: ctrl.signal }).then(value => {
      if (!ctrl.signal.aborted) setRun(value)
    }).catch(() => { if (!ctrl.signal.aborted) setError('Не удалось прочитать состояние импорта.') })
    return () => ctrl.abort()
  }, [base, reload])

  useEffect(() => {
    const signal = life.current?.signal
    if (!signal || signal.aborted || run?.status !== 'running' || !run.runId || busy || paused) return
    let gone = false
    const timer = window.setTimeout(async () => {
      try {
        const value = await request<ImportRun>(`${base}/${run.runId}/advance`, { method: 'POST', signal })
        if (!gone && !signal.aborted) setRun(value)
      } catch {
        if (!gone && !signal.aborted) { setPaused(true); setError('Ответ не получен. Продолжение перечитает сохранённое состояние.') }
      }
    }, run.retryable || run.stage === 'delivery_review' ? 1000 : 350)
    return () => { gone = true; window.clearTimeout(timer) }
  }, [base, run, busy, paused])

  async function submit(event: FormEvent) {
    event.preventDefault()
    if (busy || run?.status === 'running') return
    const signal = life.current?.signal
    if (!signal || signal.aborted) return
    setError('')
    const start = new Date(`${from}T00:00:00Z`)
    const end = new Date(`${to}T00:00:00Z`)
    if (!Number.isFinite(start.getTime()) || !Number.isFinite(end.getTime()) || end < start) {
      setError('Укажите период: начало должно быть не позже конца.'); return
    }
    end.setUTCDate(end.getUTCDate() + 1)
    setBusy(true); setPaused(false)
    try {
      const value = await request<ImportRun>(base, { body: { from: start.toISOString(), to: end.toISOString(), selection }, signal })
      if (!signal.aborted) setRun(value)
    }
    catch { if (!signal.aborted) setError('Запуск не подтверждён. Повтор запроса продолжит уже созданный импорт.') }
    finally { if (!signal.aborted) setBusy(false) }
  }

  return <section aria-label="История Т-Инвестиций" className="field">
    <h3>История Т-Инвестиций</h3>
    <form className="threshold-form" onSubmit={submit}>
      <label className="field"><span className="field-label">Начало периода</span><input type="date" value={from} required disabled={busy || run?.status === 'running'} onChange={event => setFrom(event.target.value)} /></label>
      <label className="field"><span className="field-label">Конец периода</span><input type="date" value={to} required disabled={busy || run?.status === 'running'} onChange={event => setTo(event.target.value)} /></label>
      <button type="submit" className="btn" disabled={busy || run?.status === 'running'}>Начать импорт</button>
    </form>
    <p className="muted">Даты включительно, по UTC. Загруженные данные видны в журнале счёта и не меняют финансовый журнал.</p>
    {run && <div role="status" aria-live="polite">
      <strong>{states[run.status]}</strong>
      {run.status === 'running' && <p>{run.stage === 'acquisition' ? 'Чтение страниц брокера' : 'Доставка и проверка операций'}</p>}
      {run.reason && <p>{reasons[run.reason] ?? 'Загрузка остановлена. Проверьте подключение и повторите запуск.'}</p>}
      {run.runId && <p>Страниц сохранено: {run.staged} · Страниц получено: {run.received} · Записей в ответах: {run.observed} · Отклонено: {run.rejected}</p>}
      {(run.from || run.to) && <p>Период запроса (UTC): {run.from ?? '…'} — {run.to ?? '…'}</p>}
      {run.lastSynchronization && <p>Последняя завершённая синхронизация: {moscowDateTimeText(run.lastSynchronization)}</p>}
    </div>}
    {error && <p role="alert">{error}</p>}
    {paused && <button type="button" className="btn" onClick={() => { setError(''); setPaused(false) }}>Продолжить импорт</button>}
    {showHistory && <ImportedObservations url={`/broker-connections/${account}/history`} refreshKey={run?.stage === 'closed' ? run.runId : null} />}
  </section>
}
