import { useEffect, useRef, useState } from 'react'
import { ApiError, request, UNAUTHORIZED_EVENT } from '../api/client'
import { onBrokerConnectionsChanged } from '../api/brokerConnections'

type Sharing = { selection: string; bindingVersion: string | null; chatLinked: boolean; enabled: boolean }

export default function TelegramBrokerSharing({ account, selection, linkRevision }: {
  account: string; selection: string; linkRevision: number
}) {
  const url = `/broker-connections/${account}/telegram`
  const life = useRef<AbortController | null>(null)
  const [state, setState] = useState<Sharing>()
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const [bindingChanged, setBindingChanged] = useState(false)
  const [retry, setRetry] = useState(0)

  useEffect(() => {
    const load = () => {
      life.current?.abort()
      const ctrl = new AbortController()
      life.current = ctrl
      setState(undefined); setError(''); setBusy(false)
      void request<Sharing>(url, { signal: ctrl.signal }).then(value => {
        if (ctrl.signal.aborted) return
        if (value.selection === selection) setState(value)
        else setError('Подключение изменилось. Проверьте выбранный счёт.')
      }).catch(() => { if (!ctrl.signal.aborted) setError('Не удалось проверить разрешение Telegram.') })
    }
    const abort = () => life.current?.abort()
    load()
    const unsubscribe = onBrokerConnectionsChanged(load)
    window.addEventListener(UNAUTHORIZED_EVENT, abort)
    return () => { abort(); unsubscribe(); window.removeEventListener(UNAUTHORIZED_EVENT, abort) }
  }, [url, selection, linkRevision, retry])

  async function change(enabled: boolean) {
    const signal = life.current?.signal
    const bindingVersion = state?.bindingVersion
    if (!signal || signal.aborted || busy || !state?.chatLinked || !bindingVersion) return
    setBusy(true); setError('')
    setBindingChanged(false)
    try {
      const value = await request<Sharing>(url, { method: 'PUT', body: { selection, bindingVersion, enabled }, signal })
      if (!signal.aborted) setState(value)
    } catch (failure) {
      if (!signal.aborted) {
        setState(undefined)
        if (failure instanceof ApiError && failure.status === 409) {
          setBindingChanged(true)
          setRetry(value => value + 1) // Refresh the displayed binding, never replay the mutation.
        } else setError('Изменение не подтверждено. Перечитайте разрешение.')
      }
    } finally { if (!signal.aborted) setBusy(false) }
  }

  return <div className="field">
    <label><input type="checkbox" checked={state?.enabled ?? false} disabled={!state?.chatLinked || !state.bindingVersion || busy}
      onChange={event => void change(event.target.checked)} /> Показывать состав в Telegram</label>
    {state && !state.chatLinked && <p className="muted">Сначала привяжите личный чат в настройках Telegram ниже.</p>}
    {bindingChanged && <p role="alert">Привязка Telegram изменилась. Проверьте её и задайте разрешение заново.</p>}
    {error && <><p role="alert">{error}</p><button type="button" className="btn btn-small" onClick={() => setRetry(value => value + 1)}>Проверить разрешение</button></>}
  </div>
}
