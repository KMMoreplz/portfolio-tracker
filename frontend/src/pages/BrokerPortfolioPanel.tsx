import { useEffect, useState } from 'react'
import { Link, useLocation } from 'react-router-dom'
import { ApiError, request } from '../api/client'
import { onBrokerConnectionsChanged } from '../api/brokerConnections'
import { formatDateTime } from '../api/format'
import { brokerPositionSecurityPath, type BrokerSnapshot } from '../api/brokerAnalytics'

type Props = {
  account: string
  /** Управляемый режим: снимок приходит из общего ответа аналитики вместе с числами. */
  snapshot?: BrokerSnapshot | null
  loading?: boolean
  error?: string
  onRefresh?: () => void
}

export const portfolioErrorText = 'Не удалось получить текущий состав. Обновите снимок; если ошибка повторяется, проверьте подключение в настройках.'

const kinds: Record<string, string> = {
  share: 'Акция', bond: 'Облигация', etf: 'Фонд', currency: 'Валюта', futures: 'Фьючерс', option: 'Опцион',
}
const rub = (value: string | null | undefined) => value == null ? '—' : `${value} ₽`
const returnStorageKey = (account: string) => `broker-portfolio-return:${account}`

function saveReturnScroll(account: string, ticker: string) {
  try {
    const main = document.querySelector<HTMLElement>('.app-main')
    sessionStorage.setItem(returnStorageKey(account), JSON.stringify({
      scrollTop: main?.scrollTop ?? 0,
      ticker,
    }))
  } catch { /* optional scroll memory */ }
}

export default function BrokerPortfolioPanel({ account, snapshot, loading = false, error = '', onRefresh }: Props) {
  const location = useLocation()
  const managed = onRefresh != null
  const [revision, setRevision] = useState(0)
  const [remoteSnapshot, setRemoteSnapshot] = useState<BrokerSnapshot>()
  const [remoteError, setRemoteError] = useState('')

  useEffect(() => {
    if (managed) return
    let controller: AbortController | undefined
    const load = () => {
      controller?.abort()
      controller = new AbortController()
      const { signal } = controller
      setRemoteSnapshot(undefined); setRemoteError('')
      void request<BrokerSnapshot>(`/broker-connections/${encodeURIComponent(account)}/portfolio`, { signal })
        .then(result => { if (!signal.aborted) setRemoteSnapshot(result) })
        .catch((failure: unknown) => {
          if (signal.aborted) return
          setRemoteError(failure instanceof ApiError && failure.status === 404
            ? 'Нет активного подключения к этому счёту.'
            : portfolioErrorText)
        })
    }
    load()
    const unsubscribe = onBrokerConnectionsChanged(load)
    return () => { controller?.abort(); unsubscribe() }
  }, [account, revision, managed])

  const shown = managed ? snapshot ?? undefined : remoteSnapshot
  const shownError = managed ? error : remoteError
  const busy = managed ? loading : false

  useEffect(() => {
    if (!shown) return
    try {
      const raw = sessionStorage.getItem(returnStorageKey(account))
      if (!raw) return
      sessionStorage.removeItem(returnStorageKey(account))
      const saved = JSON.parse(raw) as { scrollTop?: number; ticker?: string }
      const main = document.querySelector<HTMLElement>('.app-main')
      requestAnimationFrame(() => {
        if (main && typeof saved.scrollTop === 'number' && Number.isFinite(saved.scrollTop)) {
          main.scrollTop = saved.scrollTop
        } else if (saved.ticker) {
          document.querySelector(`[data-portfolio-ticker="${CSS.escape(saved.ticker)}"]`)?.scrollIntoView({ block: 'center' })
        }
      })
    } catch { /* ignore malformed session data */ }
  }, [account, shown])

  return <section className="card" id="broker-portfolio" aria-label="Текущий состав счёта">
    <h2 className="card-title">Текущий состав счёта</h2>
    <p className="muted">По данным Т-Инвестиций. Не зависит от импорта истории и не меняет журнал.</p>
    <div className="portfolio-toolbar">
      <button type="button" className="btn btn-small" disabled={managed ? busy : (!shown && !shownError)}
        onClick={() => {
          if (managed) { onRefresh?.(); return }
          setRemoteSnapshot(undefined); setRemoteError(''); setRevision(value => value + 1)
        }}>Обновить состав</button>
      {busy && shown && <span className="muted small" role="status">Обновляем…</span>}
    </div>
    {shownError && <p role="status">{shownError}</p>}
    {!shown && !shownError && <p role="status">Получаем состав у брокера…</p>}
    {shown && <div className={busy ? 'is-updating' : undefined}>
      <p className="muted">Получено: {formatDateTime(shown.receivedAt)} · Позиций: {shown.positions.length}</p>
      {shown.partial && <p role="status">Снимок неполный: есть неподдержанные позиции или не хватает данных. Общая стоимость не показана.</p>}
      {shown.totalRub != null && <p>Общая стоимость по данным брокера: <strong>{rub(shown.totalRub)}</strong></p>}
      {!shown.partial && shown.totalRub == null && <p>Брокер не предоставил общую стоимость в рублях.</p>}
      {(shown.sharesRub != null || shown.bondsRub != null || shown.fundsRub != null) && (
        <p>Оценки брокера по классам: акции {rub(shown.sharesRub)} · облигации {rub(shown.bondsRub)} · фонды {rub(shown.fundsRub)}.</p>
      )}
      {shown.cashRub != null ? (
        <p>Рублёвый денежный остаток: <strong>{rub(shown.cashRub)}</strong>
          {shown.cashReceivedAt && <> · получен отдельно: {formatDateTime(shown.cashReceivedAt)}</>}.</p>
      ) : <p>Рублёвый денежный остаток не подтверждён: нет достоверных данных брокера.</p>}
      {shown.positions.length === 0 ? <p>Брокер не вернул открытых позиций.</p> : (
        <div className="table-wrap"><table className="data-table" aria-label="Позиции по данным Т-Инвестиций">
          <thead><tr><th>Инструмент</th><th>Тип</th><th>Количество, шт.</th><th>Рыночная цена за 1 шт.</th><th>НКД</th><th>Стоимость позиции</th></tr></thead>
          <tbody>{shown.positions.map((position, index) => {
            const securityPath = brokerPositionSecurityPath(position)
            const ticker = position.ticker?.trim() || ''
            return <tr key={`${position.instrumentId}-${index}`} data-portfolio-ticker={ticker || undefined}>
              <td>{securityPath ? (
                <Link
                  className="ticker-link"
                  to={securityPath}
                  state={{
                    from: `${location.pathname}${location.search}`,
                    brokerReturnAccount: account,
                    brokerPositionType: position.instrumentType,
                  }}
                  onClick={() => saveReturnScroll(account, ticker)}
                >
                  {ticker}
                </Link>
              ) : (position.ticker || position.instrumentId || 'Код не получен')}
                {position.instrumentName && <div className="muted small">{position.instrumentName}</div>}</td>
              <td>{position.instrumentType ? (kinds[position.instrumentType] ?? position.instrumentType) : '—'}</td>
              <td>{position.quantity ?? 'Неизвестно'}</td>
              <td>{rub(position.unitPriceRub)}</td>
              <td>{rub(position.accruedInterestRub)}</td>
              <td>{rub(position.valueRub)}</td>
            </tr>
          })}</tbody>
        </table></div>
      )}
      {shown.positions.some(position => position.instrumentType === 'bond') && (
        <p className="muted">Цена и НКД указаны за одну бумагу. Стоимость позиции по облигации включает НКД, если брокер предоставил оба значения.</p>
      )}
    </div>}
  </section>
}
