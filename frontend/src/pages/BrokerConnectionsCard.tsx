import { useEffect, useRef, useState, type FormEvent } from 'react'
import { Link } from 'react-router-dom'
import { ApiError, request, UNAUTHORIZED_EVENT } from '../api/client'
import { brokerConnectionsChanged, brokerSnapshotAvailable, onBrokerConnectionsChanged } from '../api/brokerConnections'
import { BrokerDepositError, submitBrokerDeposit, type BrokerDepositDraft } from '../api/brokerDeposit'
import ErrorBanner from '../components/ErrorBanner'
import ImportRunPanel from './ImportRunPanel'
import BrokerPortfolioPanel from './BrokerPortfolioPanel'
import TelegramBrokerSharing from './TelegramBrokerSharing'
import { useSelectedLedger } from '../SelectedLedger'

type Environment = 'SANDBOX' | 'PRODUCTION'
type Connection = { accountId: string; environment: Environment; state: string; selection: string | null }
const path = '/broker-connections'
const label = (env: Environment) => env === 'SANDBOX' ? 'Песочница' : 'Боевой контур'
const accountMask = (ref: string) => `Счёт •••• ${ref.slice(-4)}`

export default function BrokerConnectionsCard({ demo = false, linkRevision = 0 }: { demo?: boolean; linkRevision?: number }) {
  const { selected, select: selectLedger, refresh: refreshLedger } = useSelectedLedger()
  const [loaded, setLoaded] = useState(false)
  const [enabled, setEnabled] = useState(false)
  const [connections, setConnections] = useState<Connection[]>([])
  const [environment, setEnvironment] = useState<Environment>('SANDBOX')
  const [target, setTarget] = useState('')
  const [draftId, setDraftId] = useState<string>()
  const [draftAccount, setDraftAccount] = useState<string>()
  const [shownAccount, setShownAccount] = useState<string>()
  const [delivery, setDelivery] = useState<BrokerDepositError['kind']>()
  const [accounts, setAccounts] = useState<string[]>()
  const [selection, setSelection] = useState('')
  const [busy, setBusy] = useState(false)
  const [message, setMessage] = useState('')
  const [error, setError] = useState('')
  const secret = useRef<HTMLInputElement>(null)
  const lifecycle = useRef<AbortController | null>(null)
  const refreshVersion = useRef(0)

  const refresh = async (signal: AbortSignal) => {
    const version = ++refreshVersion.current
    const rows = await request<Connection[]>(path, { signal })
    if (!signal.aborted && version === refreshVersion.current) setConnections(rows)
  }
  useEffect(() => {
    const controller = new AbortController()
    lifecycle.current = controller
    const forget = () => { controller.abort(); if (secret.current) secret.current.value = '' }
    window.addEventListener(UNAUTHORIZED_EVENT, forget)
    request<{enabled: boolean}>(`${path}/status`, { signal: controller.signal }).then(async status => {
      if (controller.signal.aborted) return
      setEnabled(status.enabled)
      setLoaded(true)
      if (status.enabled) await refresh(controller.signal)
    }).catch(() => {
      if (!controller.signal.aborted) {
        setLoaded(true)
        setError('Не удалось проверить доступность подключения.')
      }
    })
    let update: AbortController | undefined
    const unsubscribe = onBrokerConnectionsChanged(() => {
      if (controller.signal.aborted) return
      update?.abort()
      update = new AbortController()
      void refresh(update.signal).catch(() => undefined)
    })
    return () => { forget(); update?.abort(); unsubscribe(); window.removeEventListener(UNAUTHORIZED_EVENT, forget) }
  }, [])

  async function act(task: (signal: AbortSignal) => Promise<void>) {
    const signal = lifecycle.current?.signal
    if (!signal || signal.aborted || busy) return
    setBusy(true); setError(''); setMessage('')
    try { await task(signal) }
    catch { if (!signal.aborted) setError('Действие не подтверждено. Проверьте состояние подключения.') }
    finally { if (!signal.aborted) setBusy(false) }
  }

  async function loadAccounts(id: string, signal: AbortSignal, outcome = delivery) {
    let state: string
    try { ({ state } = await request<{state: string}>(`${path}/drafts/${id}`, { signal })) }
    catch (failure) {
      if (signal.aborted) return
      if (failure instanceof ApiError && failure.status === 404) {
        setDraftId(undefined)
        setError('Черновик больше недоступен. Если вы ещё не подключили счёт, начните новую попытку.')
      } else setError('Статус хранения недоступен. Проверьте статус передачи ещё раз; токен повторно не отправляется.')
      return
    }
    if (state === 'AWAITING_DEPOSIT') {
      if (outcome === 'REJECTED') {
        setError('Приёмник отклонил передачу. Токен не сохранён. Начните новую попытку.')
      } else {
        setMessage(demo
          ? 'Хранение токена не подтверждено. Проверьте статус передачи; для новой попытки откройте демо через run.py open.'
          : 'Хранение токена не подтверждено. Проверьте статус передачи. Если проблема повторяется, проверьте доверие браузера к HTTPS-приёмнику; не обходите предупреждение о сертификате.')
      }
      return
    }
    if (brokerSnapshotAvailable(state)) { await showSelected(draftAccount, signal); return }
    if (state !== 'STORED') {
      setError('Не удалось подтвердить состояние черновика. Проверьте статус передачи.')
      return
    }
    let available: string[]
    try { available = await request<string[]>(`${path}/drafts/${id}/accounts`, { method: 'POST', signal }) }
    catch {
      if (!signal.aborted) setError('Токен принят, но список счетов получить не удалось. Повторите проверку статуса передачи.')
      return
    }
    setAccounts(available); setSelection('')
    if (!available.length) setMessage('Нет открытых счетов с доступом только на чтение.')
  }

  function deposit(event: FormEvent) {
    event.preventDefault()
    void act(async signal => {
      const field = secret.current
      if (!field?.value) return
      let token = field.value
      field.value = ''
      if (demo && token !== 'synthetic-e8-demo-token') {
        setError('На демостенде можно использовать только тестовый токен. Ничего не отправлено.')
        return
      }
      setDraftId(undefined); setDraftAccount(undefined); setDelivery(undefined); setAccounts(undefined); setSelection('')
      let draft: BrokerDepositDraft
      try {
        draft = await request<BrokerDepositDraft>(`${path}/drafts`, {
          body: { environment: demo ? 'SANDBOX' : environment, accountId: target || null }, signal,
        })
      } catch {
        token = ''
        if (!signal.aborted) setError('Не удалось подготовить черновик. Токен не отправлен.')
        return
      } finally {
        if (target && !signal.aborted) brokerConnectionsChanged()
      }
      let outcome: BrokerDepositError['kind'] | undefined
      try {
        await submitBrokerDeposit(draft, token, signal)
      } catch (failure) {
        outcome = failure instanceof BrokerDepositError ? failure.kind : 'UNCONFIRMED'
      } finally { token = '' }
      if (signal.aborted) return
      if (outcome === 'NOT_SENT') {
        setError('Токен не отправлен: некорректный адрес защищённого приёмника. Проверьте настройки подключения.')
        return
      }
      setDraftId(draft.depositId); setDraftAccount(draft.accountId); setDelivery(outcome)
      // The response can be lost after a successful vault write. Re-read state, never re-send the token.
      await loadAccounts(draft.depositId, signal, outcome)
      if (target && !signal.aborted) await refresh(signal).catch(() => undefined)
    })
  }

  async function showSelected(account: string | undefined, signal: AbortSignal) {
    brokerConnectionsChanged()
    await refresh(signal)
    if (signal.aborted) return
    setDraftId(undefined); setDraftAccount(undefined); setAccounts(undefined); setSelection(''); setTarget('')
    setShownAccount(account)
    if (account) {
      await refreshLedger()
      selectLedger(account)
    }
    setMessage('Счёт подключён. Историю можно загрузить отдельно.')
  }

  function choose(event: FormEvent) {
    event.preventDefault()
    if (!draftId || !selection) return
    void act(async signal => {
      const { state } = await request<{state: string}>(`${path}/drafts/${draftId}/choose`, { body: { externalRef: selection }, signal })
      if (brokerSnapshotAvailable(state)) {
        await showSelected(draftAccount, signal)
      } else if (state === 'REVIEW_REQUIRED') {
        setError('Доступ к выбранному счёту не подтверждён. Проверьте доступность счёта у брокера. Журнал не изменён.')
      } else setError('Активация не подтверждена. Проверьте состояние подключения.')
    })
  }

  if (!loaded) return <div className="card"><h2 className="card-title">Счета Т-Инвестиций</h2><p className="muted">Проверка доступности подключения…</p></div>
  if (!enabled) return <div className="card">
    <h2 className="card-title">Счета Т-Инвестиций</h2>
    {error ? <ErrorBanner message={error} /> : (
      <p className="muted">
        Подключение API-токена Т-Инвестиций отключено в текущей конфигурации сервера (<code>app.broker-connections.enabled=false</code>).
        Для приёма read-only токена требуется контур <code>broker-sync-service</code> (mTLS/vault/Kafka); без него можно вести портфель через{' '}
        <Link to="/accounts">ручные счета единого журнала</Link>.
      </p>
    )}
  </div>
  return <div className="card">
    <h2 className="card-title">Счета Т-Инвестиций</h2>
    <p className="muted">Токен только для чтения: текущий состав счёта доступен сразу после подключения. Импорт истории запускается отдельно.</p>
    {demo && <p className="muted">Демо: доступна только песочница.</p>}
    {connections.filter(item => !demo || item.environment === 'SANDBOX').map(item => <div key={item.accountId}>
      <p>Т-Инвестиции · {brokerSnapshotAvailable(item.state) ? 'подключён' : item.state === 'REVOKED' ? 'доступ отозван' : 'ожидает подтверждения'} · {label(item.environment)} · …{item.accountId.slice(-4)}</p>
      <button type="button" className="btn" disabled={busy} onClick={() => {
        setTarget(item.accountId); setEnvironment(item.environment); setDraftId(undefined); setAccounts(undefined); setSelection(''); setMessage('')
      }}>Переподключить</button>{' '}
      <Link className="btn" to={`/accounts/${encodeURIComponent(item.accountId)}`}>Операции и выплаты</Link>{' '}
      {brokerSnapshotAvailable(item.state) && <Link className="btn" to={`/?broker=${encodeURIComponent(item.accountId)}`}>Текущий состав на главной</Link>}{' '}
      {item.state === 'ACTIVE' && <button type="button" className="btn" disabled={busy} onClick={() => void act(async signal => {
        await request(`${path}/${item.accountId}/rotate-key`, { method: 'POST', signal })
        setMessage('Запрос на ротацию ключа подтверждён; журнал счёта сохранён.')
      })}>Обновить ключ</button>}{' '}
      {item.state !== 'REVOKED' && <button type="button" className="btn" disabled={busy} onClick={() => void act(async signal => {
        await request(`${path}/${item.accountId}`, { method: 'DELETE', signal })
        setShownAccount(undefined)
        brokerConnectionsChanged()
        await refresh(signal); setMessage('Доступ отозван. Журнал сохранён.')
      })}>Отозвать доступ</button>}
      {brokerSnapshotAvailable(item.state) && item.accountId === selected && <div key={item.selection ?? item.state}>
        {shownAccount === item.accountId && <BrokerPortfolioPanel account={item.accountId} />}
        {item.selection && <TelegramBrokerSharing account={item.accountId} selection={item.selection} linkRevision={linkRevision} />}
        <ImportRunPanel account={item.accountId} selection={item.selection} showHistory={false} />
      </div>}

    </div>)}
    <form className="threshold-form" onSubmit={deposit}>
      <label className="field"><span className="field-label">Среда</span>
        <select value={demo ? 'SANDBOX' : environment} disabled={busy || !!target} onChange={event => setEnvironment(event.target.value as Environment)}>
          <option value="SANDBOX">Песочница</option>{!demo && <option value="PRODUCTION">Боевой контур</option>}
        </select>
      </label>
      {target && <button type="button" className="btn" disabled={busy} onClick={() => setTarget('')}>Отменить переподключение</button>}
      <label className="field"><span className="field-label">Токен только для чтения</span>
        <input ref={secret} type="password" autoComplete="off" required maxLength={4096} disabled={busy} />
      </label>
      <button className="btn btn-primary" disabled={busy}>Передать токен</button>
    </form>
    {draftId && !accounts && <div className="small">
      <button type="button" className="btn" disabled={busy}
        onClick={() => void act(signal => loadAccounts(draftId, signal))}>Проверить статус передачи</button>
    </div>}
    {!!accounts?.length && <form className="threshold-form" onSubmit={choose}>
      <label className="field"><span className="field-label">Счёт у брокера</span>
        <select required disabled={busy} value={selection} onChange={event => setSelection(event.target.value)}>
          <option value="">Выберите счёт</option>
          {accounts.map(ref => <option key={ref} value={ref}>{accountMask(ref)}</option>)}
        </select>
      </label>
      <button className="btn btn-primary" disabled={busy || !selection}>Подтвердить счёт</button>
    </form>}
    {error && <ErrorBanner message={error} />}
    {message && <p role="status">{message}</p>}
  </div>
}
