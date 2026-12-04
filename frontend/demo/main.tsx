import { useEffect, useState } from 'react'
import { createRoot } from 'react-dom/client'
import './style.css'

type Operation = { id: string; kind: string; date: string; quantity: string | null }
type Account = { id: string; mode: 'MANUAL' | 'BROKER'; operations: Operation[] }
type Catalog = { asOf: string; instrument: { id: number; ticker: string } | null; accounts: Account[] }
type Fraction = { numerator: string; denominator: string }
type Position = {
  quantity: string | null
  basis: { currency: string; totalCost: Fraction | null } | null
  incompleteness?: { reason: string }[]
  incompletenessReason?: string
}
type Revision = { versionId: string; action: 'CANCEL' | 'REPLACE'; reason: string }
type History = { originalVersionId: string; revisions: Revision[] }
type Snapshot = { position: Position; history: History | null; cash: Record<string, string> | null }
type Session = { token: string; catalog: Catalog }

const kinds: Record<string, string> = { DEPOSIT: 'Пополнение', BUY: 'Покупка', SELL: 'Продажа' }
const gaps: Record<string, string> = {
  UNSUPPORTED_ACTION: 'Неподдерживаемое действие по бумаге',
  AMBIGUOUS_LINK: 'Неоднозначная связь с операцией',
  INCOMPLETE_EVIDENCE: 'Недостаточно подтверждающих данных',
  INSUFFICIENT_HOLDING_HISTORY: 'Недостаточно истории владения',
}

async function json<T>(path: string, token?: string, init?: RequestInit): Promise<T> {
  const headers = new Headers(init?.headers)
  if (token) headers.set('Authorization', `Bearer ${token}`)
  if (init?.body) headers.set('Content-Type', 'application/json')
  const response = await fetch(path, { ...init, headers, cache: 'no-store', credentials: 'omit', redirect: 'error' })
  if (!response.ok) throw new Error(`Демо-сервис недоступен или отклонил запрос (HTTP ${response.status}).`)
  return response.json() as Promise<T>
}

function accountLabel(account: Account) {
  return account.mode === 'MANUAL' ? 'Ручной счёт' : 'Брокерский (синтетический)'
}

function AccountView({ session, account }: { session: Session; account: Account }) {
  const { token, catalog } = session
  const [snapshot, setSnapshot] = useState<Snapshot | null>(null)
  const [command, setCommand] = useState<string | null>(null)
  const [error, setError] = useState('')
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)
  const base = `/api/ledger-accounts/${account.id}`
  const sale = account.operations.find(op => op.kind === 'SELL')
  const revisionsPath = sale ? `${base}/operations/${sale.id}/revisions` : null

  useEffect(() => {
    const controller = new AbortController()
    read(controller.signal).then(result => {
      if (!controller.signal.aborted) setSnapshot(result)
    }).catch((failure: Error) => {
      if (!controller.signal.aborted) setError(failure.message)
    })
    return () => controller.abort()
    // AccountView is keyed by account; its inputs are fixed for the session.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  async function read(signal?: AbortSignal): Promise<Snapshot> {
    const init = { signal }
    const [position, history, cash] = await Promise.all([
      json<Position>(`${base}/positions/${catalog.instrument!.id}?asOf=${catalog.asOf}`, token, init),
      revisionsPath ? json<History>(revisionsPath, token, init) : null,
      account.mode === 'MANUAL' ? json<Record<string, string>>(`/api/ledger-demo/accounts/${account.id}/cash`, token, init) : null,
    ])
    return { position, history, cash }
  }

  async function cancel() {
    if (!revisionsPath || !snapshot?.history || busy) return
    const retry = command !== null && snapshot.history.revisions.length > 0
    const body = command ?? JSON.stringify({
      commandId: crypto.randomUUID(), expectedVersion: snapshot.history.originalVersionId,
      action: 'CANCEL', reason: 'Учебная отмена продажи',
    })
    setCommand(body)
    setBusy(true)
    setError('')
    setMessage('')
    try {
      const saved = await json<{ versionId: string }>(revisionsPath, token, { method: 'POST', body })
      const updated = await read()
      setSnapshot(updated)
      if (updated.history?.revisions.some(revision => revision.versionId === saved.versionId)) {
        setMessage(retry ? 'Тот же результат: новой ревизии нет' : 'Продажа отменена')
      }
    } catch (failure) {
      setError((failure as Error).message)
    } finally {
      setBusy(false)
    }
  }

  if (!snapshot) return error ? <p role="alert">{error}</p> : <p>Читаем журнал…</p>
  const { position, history, cash } = snapshot
  const basis = position.basis
  const total = basis?.totalCost
  const cancelled = history?.revisions.at(-1)?.action === 'CANCEL'
  const reasons = [...(position.incompleteness ?? []).map(item => item.reason),
    ...(position.incompletenessReason ? [position.incompletenessReason] : [])]
  return <>
    <section aria-labelledby="snapshot-title">
      <h2 id="snapshot-title">Снимок на {catalog.asOf} · {catalog.instrument?.ticker}</h2>
      <dl className="snapshot">
        <div><dt>Количество</dt><dd data-testid="quantity">{position.quantity ?? 'Неизвестно'}</dd></div>
        <div><dt>Себестоимость остатка</dt><dd data-testid="cost">{total
          ? `${total.numerator}${total.denominator === '1' ? '' : `/${total.denominator}`} ${basis.currency}`
          : position.quantity === '0' ? 'Нет открытой позиции' : 'Неизвестно'}</dd></div>
        {cash && <div><dt>Деньги по журналу</dt><dd data-testid="cash">{Object.entries(cash).map(([code, amount]) => `${amount} ${code}`).join(', ') || 'Нет движений'}</dd></div>}
      </dl>
      {position.quantity === null && <p className="note" data-testid="gap">{reasons.length
        ? reasons.map(reason => gaps[reason] ?? reason).join('; ') : 'Нет подтверждения полноты истории'}</p>}
    </section>
    <section aria-labelledby="journal-title">
      <h2 id="journal-title">История операций</h2>
      <p className="muted">Снимок рассчитан по журналу. Строки истории не прибавляются к остатку.</p>
      {account.operations.length === 0 ? <p>Подтверждённых операций нет.</p> : <ol className="history">
        {account.operations.map(op => <li data-testid="operation" key={op.id}>
          <span>{op.date}</span><strong>{kinds[op.kind] ?? op.kind}</strong>
          <span>{op.quantity !== null ? `${op.quantity} шт.` : ''}</span>
          {op.id === sale?.id && cancelled && <em>Отменена</em>}
        </li>)}
      </ol>}
      {history && <div className="revision">
        <p>Ревизий продажи: <strong data-testid="revision-count">{history.revisions.length}</strong></p>
        {history.revisions.map(revision => <p key={revision.versionId}>{revision.reason}</p>)}
        {(!cancelled || command) && <button type="button" disabled={busy} onClick={cancel}>
          {cancelled ? 'Повторить ту же команду' : 'Отменить продажу'}
        </button>}
      </div>}
      <p role="status">{message}</p>
      {error && <p role="alert">{error}</p>}
    </section>
  </>
}

function App() {
  const [session, setSession] = useState<Session | null>(null)
  const [selected, setSelected] = useState('')
  const [error, setError] = useState('')
  useEffect(() => {
    const abort = new AbortController()
    async function signIn() {
      const { accessToken } = await json<{ accessToken: string }>('/api/auth/login', undefined, {
        method: 'POST', signal: abort.signal,
        body: JSON.stringify({ email: 'owner@ledger-demo.invalid', password: 'ledger-demo-only' }),
      })
      const catalog = await json<Catalog>('/api/ledger-demo', accessToken, { signal: abort.signal })
      if (abort.signal.aborted) return
      setSelected(catalog.accounts.find(account => account.mode === 'MANUAL')?.id ?? catalog.accounts[0]?.id ?? '')
      setSession({ token: accessToken, catalog })
    }
    signIn().catch((failure: Error) => { if (!abort.signal.aborted) setError(failure.message) })
    return () => abort.abort()
  }, [])
  const account = session?.catalog.accounts.find(item => item.id === selected)
  return <main>
    <header><p className="eyebrow">Portfolio Tracker · локальная демонстрация</p><h1>Журнал (демо)</h1>
      <p>Только синтетические данные. Импорт и уведомления отключены.</p></header>
    {error ? <p role="alert">{error} Обновите страницу после запуска контура.</p> : !session ? <p>Подключаемся к демо-сервису…</p> :
      session.catalog.accounts.length === 0 ? <p>Нет доступных счетов.</p> : <>
        <label>Счёт <select value={selected} onChange={event => setSelected(event.target.value)}>
          {session.catalog.accounts.map(item => <option value={item.id} key={item.id}>{accountLabel(item)}</option>)}
        </select></label>
        {account && session.catalog.instrument && <AccountView key={account.id} account={account} session={session} />}
      </>}
  </main>
}

createRoot(document.getElementById('root')!).render(<App />)
