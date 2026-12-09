import { useEffect, useState, type FormEvent } from 'react'
import { ApiError, request } from '../api/client'
import { formatDateTime } from '../api/format'
import type { Settings } from '../api/types'
import ErrorBanner from '../components/ErrorBanner'
import BrokerConnectionsCard from './BrokerConnectionsCard'

/** Настройки: порог алертов на изменение цены и привязка Telegram-бота. */
export default function SettingsPage() {
  const [threshold, setThreshold] = useState('')
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState<string | null>(null)

  const [saving, setSaving] = useState(false)
  const [saveMessage, setSaveMessage] = useState<string | null>(null)
  const [saveError, setSaveError] = useState<ApiError | null>(null)

  const [codeBusy, setCodeBusy] = useState(false)
  const [codeError, setCodeError] = useState<string | null>(null)
  const [issuedCode, setIssuedCode] = useState<{ code: string; expiresAt: string | null } | null>(null)
  const [confirmation, setConfirmation] = useState('')
  const [confirming, setConfirming] = useState(false)
  const [linkConfirmed, setLinkConfirmed] = useState(false)

  function apply(next: Settings) {
    setThreshold(next.priceAlertThreshold === null ? '' : String(next.priceAlertThreshold))
  }

  useEffect(() => {
    let cancelled = false
    request<Settings>('/settings')
      .then((value) => {
        if (!cancelled) apply(value)
      })
      .catch((e: unknown) => {
        if (!cancelled) {
          setError(e instanceof Error ? e.message : 'Не удалось загрузить настройки')
        }
      })
      .finally(() => {
        if (!cancelled) setLoading(false)
      })
    return () => {
      cancelled = true
    }
  }, [])

  async function saveThreshold(event: FormEvent) {
    event.preventDefault()
    setSaving(true)
    setSaveMessage(null)
    setSaveError(null)
    try {
      const next = await request<Settings>('/settings', {
        method: 'PUT',
        body: { priceAlertThreshold: threshold === '' ? null : Number(threshold) },
      })
      apply(next)
      setSaveMessage('Сохранено')
    } catch (e) {
      setSaveError(
        e instanceof ApiError ? e : new ApiError(0, 'Не удалось сохранить настройки', {}),
      )
    } finally {
      setSaving(false)
    }
  }

  async function generateCode() {
    setCodeBusy(true)
    setCodeError(null)
    try {
      const next = await request<Settings>('/settings/telegram/link-code', { method: 'POST' })
      if (!next.telegramLinkCode) throw new Error('Сервер не вернул код привязки')
      setIssuedCode({ code: next.telegramLinkCode, expiresAt: next.telegramLinkCodeExpiresAt })
      setConfirmation('')
      setLinkConfirmed(false)
    } catch (e) {
      setCodeError(e instanceof Error ? e.message : 'Не удалось получить код')
    } finally {
      setCodeBusy(false)
    }
  }

  async function confirmLink(event: FormEvent) {
    event.preventDefault()
    setConfirming(true)
    setCodeError(null)
    setLinkConfirmed(false)
    try {
      await request<void>('/settings/telegram/confirm', { method: 'POST', body: { code: confirmation } })
      setLinkConfirmed(true)
      setConfirmation('')
      setIssuedCode(null)
    } catch (e) {
      setCodeError(e instanceof ApiError && e.status === 400
        ? 'Код подтверждения не подходит или истёк.'
        : e instanceof Error ? e.message : 'Не удалось подтвердить привязку')
    } finally {
      setConfirming(false)
    }
  }

  if (loading) return <div className="page-loading">Загрузка настроек…</div>
  if (error) return <ErrorBanner message={error} />

  return (
    <section className="page">
      <h1 className="page-title">Настройки</h1>

      <BrokerConnectionsCard />

      <div className="card">
        <h2 className="card-title">Привязка Telegram-бота</h2>
        <p className="muted">
          Получите код и отправьте <code>/start КОД</code> в личном чате с ботом.
          Затем введите здесь код подтверждения из ответа бота. На оба шага — 15 минут.
        </p>

        {issuedCode ? (
          <div className="link-code-box">
            <div className="link-code">{issuedCode.code}</div>
            <div className="muted small">
              Действует до {formatDateTime(issuedCode.expiresAt)}
            </div>
          </div>
        ) : (
          null
        )}

        {codeError && <ErrorBanner message={codeError} />}

        <button
          type="button"
          className="btn btn-primary"
          onClick={() => void generateCode()}
          disabled={codeBusy || confirming}
        >
          {codeBusy ? 'Запрашиваем…' : issuedCode ? 'Получить новый код' : 'Получить код'}
        </button>

        <form className="threshold-form" onSubmit={confirmLink}>
          <label className="field">
            <span className="field-label">Код подтверждения из ответа бота</span>
            <input type="text" inputMode="numeric" autoComplete="off" pattern="[0-9]{6}"
              maxLength={6} required value={confirmation}
              onChange={(event) => setConfirmation(event.target.value)} />
          </label>
          <button type="submit" className="btn btn-primary"
            disabled={confirming || codeBusy || !/^[0-9]{6}$/.test(confirmation)}>
            {confirming ? 'Подтверждаем…' : 'Подтвердить привязку'}
          </button>
        </form>
        {linkConfirmed && <p className="save-ok" role="status">Чат привязан. Для отвязки: /unlink в боте.</p>}
      </div>

      <div className="card">
        <h2 className="card-title">Порог алертов</h2>
        <p className="muted">
          Сохранённая настройка для ценовых алертов. Сейчас бот отправляет только напоминания
          о выплатах. Пустое поле очищает значение.
        </p>

        <form className="threshold-form" onSubmit={saveThreshold}>
          <label className="field">
            <span className="field-label">Изменение цены, %</span>
            <input
              type="number"
              step="any"
              min="0.01"
              max="100"
              value={threshold}
              onChange={(event) => setThreshold(event.target.value)}
              placeholder="например, 5"
            />
            {saveError?.fieldErrors.priceAlertThreshold && (
              <span className="field-error">{saveError.fieldErrors.priceAlertThreshold}</span>
            )}
          </label>

          <button type="submit" className="btn btn-primary" disabled={saving}>
            {saving ? 'Сохраняем…' : 'Сохранить'}
          </button>

          {saveMessage && <span className="save-ok">{saveMessage}</span>}
        </form>

        {saveError && Object.keys(saveError.fieldErrors).length === 0 && (
          <ErrorBanner message={saveError.message} />
        )}
      </div>
    </section>
  )
}
