import { useEffect, useRef, useState, type FormEvent } from 'react'
import { request, UNAUTHORIZED_EVENT } from '../api/client'

type Reconciliation = { status: string; compared: number; mismatches: number; lastSuccess: string | null }
type ImportRun = {
  runId: string | null
  status: 'idle' | 'running' | 'partial' | 'failed' | 'success'
  stage: string
  reason: string | null
  fetched: number
  staged: number
  published: number
  received: number
  observed: number
  applied: number
  pending: number
  rejected: number
  retryable: boolean
  reconciliation: Reconciliation | null
}

const states = {
  idle: 'Импорт не запускался', running: 'Импорт выполняется', partial: 'Результат частичный',
  failed: 'Импорт остановлен', success: 'Импорт сверен',
}
const reasons: Record<string, string> = {
  coverage_unproved: 'Покрытие истории не подтверждено.', evidence_needed: 'Не для всех операций есть подтверждение проводки.',
  retry_backoff: 'Связь временно недоступна. Повторим после паузы.', grant_closed: 'Допуск истёк или отозван. Уже сохранённые данные не удалены.',
  cursor_cycle: 'Брокер вернул повторяющийся курсор. Нужен новый запуск.',
  cursor_rejected: 'Курсор больше не принят. Нужен новый запуск.',
  balance_mismatch: 'Деньги или позиции расходятся с контрольным снимком.', cut_unproved: 'Не подтверждено, что сравниваются остатки на один момент.',
  balance_unproved: 'Не для всех остатков есть подтверждённое значение.', statement_conflict: 'Обнаружено противоречие в подтверждающих данных.',
  delivery_parked: 'Доставка остановилась после нескольких попыток.', delivery_conflict: 'Получены несовместимые данные одного запуска.',
  source_http: 'Источник не принял запрос. Проверьте подключение и период.', invalid_response: 'Источник вернул неподдерживаемый ответ.',
}

export default function ImportRunPanel({ account }: { account: string }) {
  const base = `/broker-connections/${account}/imports`
  const [run, setRun] = useState<ImportRun>()
  const [from, setFrom] = useState('')
  const [to, setTo] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [paused, setPaused] = useState(false)
  const life = useRef<AbortController | null>(null)

  useEffect(() => {
    const ctrl = new AbortController()
    life.current = ctrl
    const forget = () => ctrl.abort()
    window.addEventListener(UNAUTHORIZED_EVENT, forget)
    request<ImportRun>(base, { signal: ctrl.signal }).then(value => {
      if (!ctrl.signal.aborted) setRun(value)
    }).catch(() => { if (!ctrl.signal.aborted) setError('Не удалось прочитать состояние импорта.') })
    return () => { ctrl.abort(); window.removeEventListener(UNAUTHORIZED_EVENT, forget) }
  }, [base])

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
    try { setRun(await request<ImportRun>(base, { body: { from: start.toISOString(), to: end.toISOString() }, signal })) }
    catch { if (!signal.aborted) setError('Запуск не подтверждён. Повтор запроса продолжит уже созданный импорт.') }
    finally { if (!signal.aborted) setBusy(false) }
  }

  async function reconcile() {
    const signal = life.current?.signal
    if (!signal || signal.aborted || !run?.runId || busy) return
    setBusy(true); setError('')
    try { setRun(await request<ImportRun>(`${base}/${run.runId}/reconcile`, { method: 'POST', signal })) }
    catch { if (!signal.aborted) setError('Сверка не подтверждена. Сохранённые операции не изменены.') }
    finally { if (!signal.aborted) setBusy(false) }
  }

  return <section aria-label="Импорт истории" className="field">
    <h3>Импорт истории</h3>
    <form className="threshold-form" onSubmit={submit}>
      <label className="field"><span className="field-label">Начало периода</span><input type="date" value={from} required disabled={busy || run?.status === 'running'} onChange={event => setFrom(event.target.value)} /></label>
      <label className="field"><span className="field-label">Конец периода</span><input type="date" value={to} required disabled={busy || run?.status === 'running'} onChange={event => setTo(event.target.value)} /></label>
      <button type="submit" className="btn" disabled={busy || run?.status === 'running'}>Начать импорт</button>
    </form>
    <p className="muted">Даты включительно, по UTC. Загрузка не отправляет торговых поручений.</p>
    {run && <div role="status" aria-live="polite">
      <strong>{states[run.status]}</strong>
      {run.status === 'running' && <p>{run.stage === 'acquisition' ? 'Чтение страниц брокера' : 'Доставка и проверка операций'}</p>}
      {run.reason && <p>{reasons[run.reason] ?? 'Для завершения этого запуска нужна проверка.'}</p>}
      {run.runId && <p>Страниц сохранено: {run.staged} · Страниц получено: {run.received} · Операций применено: {run.applied} · Ожидают подтверждения: {run.pending} · Отклонено: {run.rejected}</p>}
      {run.reconciliation && <p>Сверено: {run.reconciliation.compared} · Расхождений: {run.reconciliation.mismatches}</p>}
      {run.reconciliation?.lastSuccess && <p>Последняя подтверждённая сверка: {new Date(run.reconciliation.lastSuccess).toLocaleString('ru-RU')}</p>}
    </div>}
    {error && <p role="alert">{error}</p>}
    {paused && <button type="button" className="btn" onClick={() => { setError(''); setPaused(false) }}>Продолжить импорт</button>}
    {run?.runId && run.status !== 'running' && run.status !== 'failed' && <button type="button" className="btn" disabled={busy} onClick={() => void reconcile()}>Повторить сверку</button>}
  </section>
}
