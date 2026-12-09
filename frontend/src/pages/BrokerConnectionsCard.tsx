import { useEffect, useRef, useState, type FormEvent } from 'react'
import { request, UNAUTHORIZED_EVENT } from '../api/client'
import { submitBrokerDeposit, type BrokerDepositDraft } from '../api/brokerDeposit'
import ErrorBanner from '../components/ErrorBanner'
import ImportRunPanel from './ImportRunPanel'

type Environment = 'SANDBOX' | 'PRODUCTION'
type Connection = { accountId: string; environment: Environment; state: string }
const path = '/broker-connections'
const label = (env: Environment) => env === 'SANDBOX' ? 'Песочница' : 'Боевой контур'

export default function BrokerConnectionsCard() {
  const [enabled, setEnabled] = useState(false)
  const [connections, setConnections] = useState<Connection[]>([])
  const [environment, setEnvironment] = useState<Environment>('SANDBOX')
  const [target, setTarget] = useState('')
  const [draftId, setDraftId] = useState<string>()
  const [accounts, setAccounts] = useState<string[]>()
  const [selection, setSelection] = useState('')
  const [busy, setBusy] = useState(false)
  const [message, setMessage] = useState('')
  const [error, setError] = useState('')
  const secret = useRef<HTMLInputElement>(null)
  const lifecycle = useRef<AbortController | null>(null)

  const refresh = async (signal: AbortSignal) => setConnections(await request<Connection[]>(path, { signal }))
  useEffect(() => {
    const controller = new AbortController()
    lifecycle.current = controller
    const forget = () => { controller.abort(); if (secret.current) secret.current.value = '' }
    window.addEventListener(UNAUTHORIZED_EVENT, forget)
    request<{enabled: boolean}>(`${path}/status`, { signal: controller.signal }).then(async status => {
      if (controller.signal.aborted) return
      setEnabled(status.enabled)
      if (status.enabled) await refresh(controller.signal)
    }).catch(() => { if (!controller.signal.aborted) setError('Не удалось проверить доступность подключения.') })
    return () => { forget(); window.removeEventListener(UNAUTHORIZED_EVENT, forget) }
  }, [])

  async function act(task: (signal: AbortSignal) => Promise<void>) {
    const signal = lifecycle.current?.signal
    if (!signal || signal.aborted || busy) return
    setBusy(true); setError(''); setMessage('')
    try { await task(signal) }
    catch { if (!signal.aborted) setError('Действие не подтверждено. Проверьте состояние подключения.') }
    finally { if (!signal.aborted) setBusy(false) }
  }

  async function loadAccounts(id: string, signal: AbortSignal) {
    const { state } = await request<{state: string}>(`${path}/drafts/${id}`, { signal })
    if (state === 'AWAITING_DEPOSIT') { setMessage('Запись токена не подтверждена. Проверьте статус или начните новую попытку.'); return }
    if (state === 'ACTIVE') { await refresh(signal); setDraftId(undefined); setAccounts(undefined); setSelection(''); return }
    const available = await request<string[]>(`${path}/drafts/${id}/accounts`, { method: 'POST', signal })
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
      setDraftId(undefined); setAccounts(undefined); setSelection('')
      let id: string | undefined
      try {
        const draft = await request<BrokerDepositDraft>(`${path}/drafts`, {
          body: { environment, accountId: target || null }, signal,
        })
        id = draft.depositId
        setDraftId(id)
        await submitBrokerDeposit(draft, token, signal)
      } catch (failure) {
        if (!id) throw failure
      } finally { token = '' }
      if (!signal.aborted && id) await loadAccounts(id, signal)
    })
  }

  function choose(event: FormEvent) {
    event.preventDefault()
    if (!draftId || !selection) return
    void act(async signal => {
      const { state } = await request<{state: string}>(`${path}/drafts/${draftId}/choose`, { body: { externalRef: selection }, signal })
      if (state === 'ACTIVE') {
        setDraftId(undefined); setAccounts(undefined); setSelection(''); setTarget('')
        await refresh(signal)
        setMessage('Счёт подключён. История не загружалась.')
      } else setMessage('Подключение не активировано: требуется подтверждение доступа или связи со счётом.')
    })
  }

  if (!enabled) return error ? <ErrorBanner message={error} /> : null
  return <div className="card">
    <h2 className="card-title">Счета Т-Инвестиций</h2>
    <p className="muted">Используйте токен только для чтения. Подключение не оформляет сделки и не загружает историю.</p>
    {connections.map(item => <div key={item.accountId}>
      <p>{label(item.environment)} · {item.accountId} · {item.state === 'ACTIVE' ? 'Подключён' : item.state === 'REVOKED' ? 'Доступ отозван' : 'Ожидает подтверждения'}</p>
      <button type="button" className="btn" disabled={busy} onClick={() => {
        setTarget(item.accountId); setEnvironment(item.environment); setDraftId(undefined); setAccounts(undefined); setSelection(''); setMessage('')
      }}>Переподключить</button>{' '}
      {item.state !== 'REVOKED' && <button type="button" className="btn" disabled={busy} onClick={() => void act(async signal => {
        await request(`${path}/${item.accountId}`, { method: 'DELETE', signal })
        await refresh(signal); setMessage('Доступ отозван. Журнал сохранён.')
      })}>Отозвать доступ</button>}
      {item.state === 'ACTIVE' && <ImportRunPanel account={item.accountId} />}
    </div>)}
    <form className="threshold-form" onSubmit={deposit}>
      <label className="field"><span className="field-label">Среда</span>
        <select value={environment} disabled={busy || !!target} onChange={event => setEnvironment(event.target.value as Environment)}>
          <option value="SANDBOX">Песочница</option><option value="PRODUCTION">Боевой контур</option>
        </select>
      </label>
      {target && <button type="button" className="btn" disabled={busy} onClick={() => setTarget('')}>Подключить другой счёт</button>}
      <label className="field"><span className="field-label">Токен только для чтения</span>
        <input ref={secret} type="password" autoComplete="off" required maxLength={4096} disabled={busy} />
      </label>
      <button className="btn btn-primary" disabled={busy}>Передать токен</button>
    </form>
    {draftId && !accounts && <button type="button" className="btn" disabled={busy}
      onClick={() => void act(signal => loadAccounts(draftId, signal))}>Проверить статус передачи</button>}
    {!!accounts?.length && <form className="threshold-form" onSubmit={choose}>
      <label className="field"><span className="field-label">Счёт для импорта</span>
        <select required disabled={busy} value={selection} onChange={event => setSelection(event.target.value)}>
          <option value="">Выберите счёт</option>
          {accounts.map(ref => <option key={ref} value={ref}>{ref}</option>)}
        </select>
      </label>
      <button className="btn btn-primary" disabled={busy || !selection}>Подтвердить счёт</button>
    </form>}
    {error && <ErrorBanner message={error} />}
    {message && <p role="status">{message}</p>}
  </div>
}
