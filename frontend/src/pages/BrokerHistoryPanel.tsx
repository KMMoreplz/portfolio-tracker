import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import { Link } from 'react-router-dom';
import { request } from '../api/client';
import { decimalText, moneyText, moscowDateTimeText } from '../api/decimal';
import { brokerConnectionsChanged, brokerHistoryPagination, type ImportedObservations, type ImportView } from '../api/brokerConnections';
import { useSelectedLedger } from '../SelectedLedger';
import ImportRunPanel from './ImportRunPanel';
import { calendarPath } from './paymentJournal';

const pageSize = 100;
export const operationLabels: Record<string, string> = {
  OPERATION_TYPE_BUY: 'Покупка', OPERATION_TYPE_SELL: 'Продажа', OPERATION_TYPE_BUY_CARD: 'Покупка с карты',
  OPERATION_TYPE_INPUT: 'Пополнение', OPERATION_TYPE_OUTPUT: 'Вывод', OPERATION_TYPE_DIVIDEND: 'Дивиденд',
  OPERATION_TYPE_COUPON: 'Купон', OPERATION_TYPE_DIVIDEND_TAX: 'Налог на дивиденд', OPERATION_TYPE_TAX: 'Налог',
  OPERATION_TYPE_BROKER_FEE: 'Комиссия брокера', OPERATION_TYPE_SERVICE_FEE: 'Комиссия за обслуживание',
  OPERATION_TYPE_BOND_REPAYMENT_FULL: 'Погашение номинала', OPERATION_TYPE_BOND_REPAYMENT: 'Частичное погашение',
  OPERATION_TYPE_OVERNIGHT: 'Овернайт', OPERATION_TYPE_ACCRUED_INTEREST: 'НКД',
};
const statusLabels: Record<string, string> = {
  OPERATION_STATE_EXECUTED: 'Исполнено', OPERATION_STATE_CANCELED: 'Отменено', OPERATION_STATE_PROGRESS: 'В процессе',
};
export const operationLabel = (type: string | null) => type ? operationLabels[type] || 'Другая операция брокера' : 'Тип не указан';
export const operationStatusLabel = (status: string | null) => status ? statusLabels[status] || 'Статус у брокера неизвестен' : 'Статус не указан';

type Filters = { from: string; to: string; type: string; instrument: string; status: string };
const emptyFilters: Filters = { from: '', to: '', type: '', instrument: '', status: '' };

export default function BrokerHistoryPanel({ account, payment }: { account: string; payment: { id: string; month: string } | null }) {
  const operationId = payment?.id;
  const { selectedConnection } = useSelectedLedger();
  const [filters, setFilters] = useState<Filters>(emptyFilters);
  const [applied, setApplied] = useState<Filters>(emptyFilters);
  const [offset, setOffset] = useState(0);
  const [page, setPage] = useState<ImportedObservations | null>(null);
  const [error, setError] = useState('');
  const [reload, setReload] = useState(0);
  const [run, setRun] = useState<ImportView | null>(null);
  const notified = useRef('');

  useEffect(() => {
    const controller = new AbortController();
    setPage(null);
    setError('');
    const params = new URLSearchParams({ offset: String(offset), limit: String(pageSize) });
    if (operationId) params.set('operationId', operationId);
    else Object.entries(applied).forEach(([key, value]) => { if (value) params.set(key, value); });
    request<ImportedObservations>(`/broker-connections/${encodeURIComponent(account)}/history?${params}`, { signal: controller.signal })
      .then(result => { if (!controller.signal.aborted) setPage(result); })
      .catch(() => { if (!controller.signal.aborted) setError('Сохранённую историю не удалось загрузить. Проверьте доступ и повторите.'); });
    return () => controller.abort();
  }, [account, applied, offset, reload, operationId]);

  const runChanged = useCallback((next: ImportView | null) => {
    setRun(next);
    if (!next?.runId || (next.status !== 'success' && next.status !== 'failed' && next.status !== 'partial')) return;
    const key = `${next.runId}:${next.status}:${next.received}:${next.observed}`;
    if (notified.current === key) return;
    notified.current = key;
    setOffset(0);
    setReload(value => value + 1);
    brokerConnectionsChanged();
  }, []);

  const submit = (event: FormEvent) => {
    event.preventDefault();
    setOffset(0);
    setApplied({ ...filters, instrument: filters.instrument.trim() });
  };
  const reset = () => {
    setFilters(emptyFilters);
    setApplied(emptyFilters);
    setOffset(0);
  };

  return <section className="card" aria-label="Журнал Т-Инвестиций">
    <h2 className="card-title">Операции и выплаты Т-Инвестиций</h2>
    <p className="muted">Сохранённые ответы брокера за выбранные периоды. Ручное редактирование и проведение операций не требуются.</p>
    {run?.lastSynchronization && <p role="status">Последняя успешная синхронизация: {moscowDateTimeText(run.lastSynchronization)}</p>}
    {run?.status === 'success' && <p role="status" data-sync-state="success">Синхронизация завершена. Записей в ответах: {run.observed}.</p>}
    {(run?.status === 'failed' || run?.status === 'partial') && <p role="alert">Последний запуск остановлен. Доступные ранее записи остаются в журнале.</p>}
    <details className="import-details">
      <summary>Загрузить или обновить период</summary>
      <ImportRunPanel account={account} selection={selectedConnection?.selection} showHistory={false} onChange={runChanged} />
    </details>

    {payment && <p>
      <Link to={calendarPath(account, payment.month)}>Назад к календарю</Link>{' · '}
      <Link to={`/accounts/${encodeURIComponent(account)}`}>Показать весь журнал</Link>
    </p>}
    {!payment && <form className="history-filters" onSubmit={submit} aria-label="Фильтры операций">
      <div className="history-filter-dates">
        <label className="field"><span className="field-label">С даты</span><input type="date" value={filters.from} onChange={event => setFilters({ ...filters, from: event.target.value })} /></label>
        <label className="field"><span className="field-label">По дату</span><input type="date" value={filters.to} onChange={event => setFilters({ ...filters, to: event.target.value })} /></label>
      </div>
      <div className="history-filter-main">
        <label className="field"><span className="field-label">Тип</span><select value={filters.type} onChange={event => setFilters({ ...filters, type: event.target.value })}>
          <option value="">Все типы</option>{Object.entries(operationLabels).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
        </select></label>
        <label className="field history-filter-instrument"><span className="field-label">Инструмент</span><input value={filters.instrument} maxLength={128} placeholder="Тикер или название" onChange={event => setFilters({ ...filters, instrument: event.target.value })} /></label>
        <label className="field"><span className="field-label">Статус</span><select value={filters.status} onChange={event => setFilters({ ...filters, status: event.target.value })}>
          <option value="">Все статусы</option><option value="OPERATION_STATE_EXECUTED">Исполнено</option>
          <option value="OPERATION_STATE_CANCELED">Отменено</option><option value="OPERATION_STATE_PROGRESS">В процессе</option>
        </select></label>
        <div className="history-filter-actions">
          <button className="btn btn-primary" type="submit">Применить</button>
          <button className="btn" type="button" onClick={reset}>Сбросить</button>
        </div>
      </div>
    </form>}

    {error && <p role="alert">{error} <button type="button" className="btn btn-small" onClick={() => setReload(value => value + 1)}>Повторить</button></p>}
    {!page && !error && <p role="status">Загрузка операций…</p>}
    {page && <>
      <p className="muted" data-history-summary>Всего записей: {page.total} · Исполнено: {page.executed} · Отменено: {page.canceled} · По фильтру: {page.filtered}</p>
      {page.items.length === 0 ? <p>{operationId ? 'Эта операция недоступна в текущем источнике.' : page.total === 0 ? 'Синхронизированных операций пока нет. Выберите период и начните загрузку.' : 'По заданным фильтрам операций нет.'}</p> :
        <div className="table-wrap"><table className="data-table" aria-label="Операции Т-Инвестиций">
          <thead><tr><th>Дата и время (Москва)</th><th>Операция</th><th>Статус</th><th>Инструмент</th><th className="num">Количество</th><th className="num">Цена</th><th className="num">Сумма</th></tr></thead>
          <tbody>{page.items.map(item => <tr key={item.id} data-operation-id={item.id}>
            <td>{moscowDateTimeText(item.sourceTime)}{item.id === operationId && <div className="badge badge-cached">Из календаря</div>}</td>
            <td>{operationLabel(item.type)}</td>
            <td>{operationStatusLabel(item.sourceStatus)}</td>
            <td>{item.ticker || item.figi ? <strong>{item.ticker || item.figi}</strong> : 'Не указан'}{item.instrumentName && <div className="muted small">{item.instrumentName}</div>}</td>
            <td className="num">{decimalText(item.quantity)}</td>
            <td className="num">{moneyText(item.unitPrice, item.priceCurrency)}</td>
            <td className="num">{moneyText(item.paymentAmount, item.paymentCurrency)}</td>
          </tr>)}</tbody>
        </table></div>}
      {!payment && (() => {
        const pager = brokerHistoryPagination(offset, pageSize, page.filtered);
        return <div className="pagination" aria-label="Пагинация операций">
          <button type="button" className="btn" disabled={!pager.hasPrev} onClick={() => setOffset(Math.max(0, offset - pageSize))}>Предыдущая страница</button>
          <span className="muted" data-history-page>{pager.label}</span>
          <button type="button" className="btn" disabled={!pager.hasNext} onClick={() => setOffset(offset + pageSize)}>Следующая страница</button>
        </div>;
      })()}
    </>}
  </section>;
}
