import { useEffect, useState } from 'react'
import { ApiError, request } from '../api/client'
import { onBrokerConnectionsChanged } from '../api/brokerConnections'
import { formatDateTime } from '../api/format'

type Snapshot = {
  receivedAt: string
  positions: Array<{
    instrumentId: string | null; ticker: string | null; instrumentType: string | null; quantity: string | null
    instrumentName?: string | null
    unitPriceRub: string | null; accruedInterestRub: string | null; valueRub: string | null
  }>
  sharesRub: string | null
  bondsRub: string | null
  fundsRub: string | null
  totalRub: string | null
  cashRub: string | null
  cashReceivedAt: string | null
  partial: boolean
}

const kinds: Record<string, string> = {
  share: 'Акция', bond: 'Облигация', etf: 'Фонд', currency: 'Валюта', futures: 'Фьючерс', option: 'Опцион',
}
const rub = (value: string | null | undefined) => value == null ? '—' : `${value} ₽`

export default function BrokerPortfolioPanel({ account }: { account: string }) {
  const [revision, setRevision] = useState(0)
  const [snapshot, setSnapshot] = useState<Snapshot>()
  const [error, setError] = useState('')

  useEffect(() => {
    let controller: AbortController | undefined
    const load = () => {
      controller?.abort()
      controller = new AbortController()
      const { signal } = controller
      setSnapshot(undefined); setError('')
      void request<Snapshot>(`/broker-connections/${encodeURIComponent(account)}/portfolio`, { signal })
        .then(result => { if (!signal.aborted) setSnapshot(result) })
        .catch((failure: unknown) => {
          if (signal.aborted) return
          setError(failure instanceof ApiError && failure.status === 404
            ? 'Нет активного подключения к этому счёту.'
            : 'Не удалось получить текущий состав. Обновите снимок; если ошибка повторяется, проверьте подключение в настройках.')
        })
    }
    load()
    const unsubscribe = onBrokerConnectionsChanged(load)
    return () => { controller?.abort(); unsubscribe() }
  }, [account, revision])

  return <section className="card" id="broker-portfolio" aria-label="Текущий состав счёта">
    <h2 className="card-title">Текущий состав счёта</h2>
    <p className="muted">По данным Т-Инвестиций. Не зависит от импорта истории и не меняет журнал.</p>
    <button type="button" className="btn btn-small" disabled={!snapshot && !error}
      onClick={() => { setSnapshot(undefined); setError(''); setRevision(value => value + 1) }}>Обновить состав</button>
    {error && <p role="status">{error}</p>}
    {!snapshot && !error && <p role="status">Получаем состав у брокера…</p>}
    {snapshot && <>
      <p className="muted">Получено: {formatDateTime(snapshot.receivedAt)} · Позиций: {snapshot.positions.length}</p>
      {snapshot.partial && <p role="status">Снимок неполный: есть неподдержанные позиции или не хватает данных. Общая стоимость не показана.</p>}
      {snapshot.totalRub != null && <p>Общая стоимость по данным брокера: <strong>{rub(snapshot.totalRub)}</strong></p>}
      {!snapshot.partial && snapshot.totalRub == null && <p>Брокер не предоставил общую стоимость в рублях.</p>}
      {(snapshot.sharesRub != null || snapshot.bondsRub != null || snapshot.fundsRub != null) && (
        <p>Оценки брокера по классам: акции {rub(snapshot.sharesRub)} · облигации {rub(snapshot.bondsRub)} · фонды {rub(snapshot.fundsRub)}.</p>
      )}
      {snapshot.cashRub != null ? (
        <p>Рублёвый денежный остаток: <strong>{rub(snapshot.cashRub)}</strong>
          {snapshot.cashReceivedAt && <> · получен отдельно: {formatDateTime(snapshot.cashReceivedAt)}</>}.</p>
      ) : <p>Рублёвый денежный остаток не подтверждён: нет достоверных данных брокера.</p>}
      {snapshot.positions.length === 0 ? <p>Брокер не вернул открытых позиций.</p> : (
        <div className="table-wrap"><table className="data-table" aria-label="Позиции по данным Т-Инвестиций">
          <thead><tr><th>Инструмент</th><th>Тип</th><th>Количество, шт.</th><th>Цена за 1 шт.</th><th>НКД</th><th>Стоимость позиции</th></tr></thead>
          <tbody>{snapshot.positions.map((position, index) => <tr key={`${position.instrumentId}-${index}`}>
            <td>{position.ticker || position.instrumentId || 'Код не получен'}
              {position.instrumentName && <div className="muted small">{position.instrumentName}</div>}</td>
            <td>{position.instrumentType ? (kinds[position.instrumentType] ?? position.instrumentType) : '—'}</td>
            <td>{position.quantity ?? 'Неизвестно'}</td>
            <td>{rub(position.unitPriceRub)}</td>
            <td>{rub(position.accruedInterestRub)}</td>
            <td>{rub(position.valueRub)}</td>
          </tr>)}</tbody>
        </table></div>
      )}
      {snapshot.positions.some(position => position.instrumentType === 'bond') && (
        <p className="muted">Цена и НКД указаны за одну бумагу. Стоимость позиции по облигации включает НКД, если брокер предоставил оба значения.</p>
      )}
    </>}
  </section>
}
