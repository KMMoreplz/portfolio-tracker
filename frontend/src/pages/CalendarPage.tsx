import { useEffect, useMemo, useRef, useState } from 'react';
import { Link, useSearchParams } from 'react-router-dom';
import { ApiError, request } from '../api/client';
import { moneyText, moscowDateText, moscowDateTimeText, sumDecimals } from '../api/decimal';
import { onBrokerConnectionsChanged, type SourceCalendar, type SourceCalendarItem } from '../api/brokerConnections';
import {
  couponIssueLabel,
  couponIssueReasonText,
  couponMoneyText,
  couponQuantityText,
  currentMoscowMonth,
  expectedCouponsEmptyMessage,
  expectedCouponsPath,
  type ExpectedCoupons,
} from '../api/expectedCoupons';
import type { LedgerCalendar } from '../api/ledgerAnalytics';
import AccountSelector from '../components/AccountSelector';
import { useSelectedLedger } from '../SelectedLedger';
import { operationLabel } from './BrokerHistoryPanel';
import { calendarMonth, paymentJournalPath } from './paymentJournal';

export default function CalendarPage() {
  const { selected, selectedAccount, sourceKey, loaded } = useSelectedLedger();
  const [params, setParams] = useSearchParams();
  const month = calendarMonth(params.get('month'));
  const changeMonth = (next: string) => {
    if (!calendarMonth(next)) return;
    setParams({ accountId: selected, month: next }, { replace: true });
  };
  return <section className="page">
    <div className="page-header"><h1 className="page-title">Календарь выплат</h1></div>
    <AccountSelector />
    {!loaded && <p>Загрузка счетов…</p>}
    {loaded && !selected && <p>Выберите счёт, чтобы увидеть его выплаты.</p>}
    {selectedAccount?.mode === 'BROKER' && <BrokerCalendar key={sourceKey} account={selected} month={month} onMonthChange={changeMonth} />}
    {selectedAccount?.mode === 'MANUAL' && <ManualCalendar key={sourceKey} account={selected} month={month} onMonthChange={changeMonth} />}
  </section>;
}

function MonthControl({ month, onChange }: { month: string; onChange: (month: string) => void }) {
  const shift = (delta: number) => {
    const [year, current] = month.split('-').map(Number);
    const date = new Date(Date.UTC(year, current - 1 + delta, 1));
    onChange(date.toISOString().slice(0, 7));
  };
  return <div className="month-control">
    <button type="button" className="btn btn-small" onClick={() => shift(-1)}>Предыдущий месяц</button>{' '}
    <label>Месяц: <input type="month" value={month} onChange={event => onChange(event.target.value)} /></label>{' '}
    <button type="button" className="btn btn-small" onClick={() => shift(1)}>Следующий месяц</button>
  </div>;
}

type CalendarProps = { account: string; month: string; onMonthChange: (month: string) => void };

function BrokerCalendar({ account, month, onMonthChange }: CalendarProps) {
  const [result, setResult] = useState<SourceCalendar | null>(null);
  const [error, setError] = useState('');
  const [reload, setReload] = useState(0);
  useEffect(() => onBrokerConnectionsChanged(() => setReload(value => value + 1)), []);
  useEffect(() => {
    const controller = new AbortController();
    setResult(null);
    setError('');
    const query = `?calendar=true${month ? `&month=${encodeURIComponent(month)}` : ''}`;
    request<SourceCalendar>(`/broker-connections/${encodeURIComponent(account)}/history${query}`, { signal: controller.signal })
      .then(value => {
        if (controller.signal.aborted) return;
        setResult(value);
      })
      .catch(() => { if (!controller.signal.aborted) setError('Не удалось загрузить календарь брокера.'); });
    return () => controller.abort();
  }, [account, month, reload]);
  const initialMoscowMonth = useMemo(() => currentMoscowMonth(), []);
  const effectiveMonth = month || result?.month || initialMoscowMonth;
  return <>
    <section className="card" aria-label="Календарь Т-Инвестиций">
      <MonthControl month={effectiveMonth} onChange={onMonthChange} />
      {error && <p role="alert">{error} <button className="btn btn-small" onClick={() => setReload(value => value + 1)}>Повторить</button></p>}
      {!error && !result && <p role="status">Загрузка выплат…</p>}
      {result && <>
        {result.lastSynchronization ? <p className="muted">Исполненные выплаты из сохранённой истории. Последняя синхронизация: {moscowDateTimeText(result.lastSynchronization)}</p> :
          <p>Синхронизация ещё не завершена. <Link to={`/accounts/${encodeURIComponent(account)}`}>Выбрать период и загрузить операции</Link>.</p>}
        <PaymentTable account={account} month={result.month} items={result.payments} empty={result.lastSynchronization ? 'В этом месяце исполненных дивидендов и купонов нет.' : 'Нет данных до первой завершённой синхронизации.'} />
        <Totals totals={result.totals.filter(total => total.type !== 'OPERATION_TYPE_DIVIDEND_TAX')} />
        {result.taxes.length > 0 && <details open={result.payments.length === 0}>
          <summary>Налоги на дивиденды за месяц ({result.taxes.length})</summary>
          <PaymentTable account={account} month={result.month} items={result.taxes} empty="Налогов нет" label="Налоги на дивиденды" />
          <Totals totals={result.totals.filter(total => total.type === 'OPERATION_TYPE_DIVIDEND_TAX')} />
        </details>}
        <p className="muted small">Даты соответствуют московскому календарю. Налоги показаны отдельно и не вычитаются из дивидендов.</p>
      </>}
    </section>
    <ExpectedCouponsSection key={`${account}:${effectiveMonth}`} account={account} month={effectiveMonth} reloadToken={reload} />
  </>;
}

function ExpectedCouponsSection({ account, month, reloadToken }: { account: string; month: string; reloadToken: number }) {
  const [data, setData] = useState<ExpectedCoupons | null>(null);
  const [error, setError] = useState('');
  const [retry, setRetry] = useState(0);
  const generation = useRef(0);
  useEffect(() => {
    const current = ++generation.current;
    const controller = new AbortController();
    setData(null);
    setError('');
    request<ExpectedCoupons>(expectedCouponsPath(account, month), { signal: controller.signal })
      .then(value => {
        if (controller.signal.aborted || generation.current !== current) return;
        setData(value);
      })
      .catch((failure: unknown) => {
        if (controller.signal.aborted || generation.current !== current) return;
        setError(failure instanceof ApiError && failure.status === 404
          ? 'Нет активного подключения к выбранному счёту.'
          : 'Не удалось загрузить ожидаемые купоны.');
      });
    return () => controller.abort();
  }, [account, month, reloadToken, retry]);

  const showRetry = Boolean(error) || data?.status === 'unavailable' && data.reason !== 'broker_connection_unavailable';
  return <section className="card" aria-label="Ожидаемые купоны">
    <h2 className="card-title">Ожидаемые купоны</h2>
    <p className="muted small">Валовая оценка по текущему остатку облигаций выбранного счёта. Это не факт зачисления и не гарантия владения на дату фиксации; суммы не входят в журнал, фактические итоги месяца, деньги или доходность.</p>
    {error && <p role="alert">{error} {showRetry && <button type="button" className="btn btn-small" onClick={() => setRetry(value => value + 1)}>Повторить</button>}</p>}
    {!error && !data && <p role="status">Загрузка ожидаемых купонов…</p>}
    {!error && data && <>
      {data.snapshotAt && <p className="muted small">Текущий снимок брокера: {moscowDateTimeText(data.snapshotAt)} · Источник расписания: MOEX ISS</p>}
      {data.status === 'unavailable' ? (
        <p role="alert">{expectedCouponsEmptyMessage(data)} {showRetry && <button type="button" className="btn btn-small" onClick={() => setRetry(value => value + 1)}>Повторить</button>}</p>
      ) : data.coupons.length === 0 ? (
        <p role="status">{expectedCouponsEmptyMessage(data)}</p>
      ) : (
        <div className="table-wrap"><table className="data-table" aria-label="Ожидаемые купоны по облигациям">
          <thead><tr><th>Дата (Москва)</th><th>Выпуск</th><th className="num">На 1 бумагу</th><th className="num">Количество</th><th className="num">Оценка (валовая)</th></tr></thead>
          <tbody>{data.coupons.map(item => <tr key={`${item.isin}:${item.couponDate}`}>
            <td>{moscowDateText(`${item.couponDate}T00:00:00Z`)}</td>
            <td>{item.instrumentName || item.ticker || item.isin}
              <div className="muted small">{item.isin}{item.ticker && item.ticker !== item.isin ? ` · ${item.ticker}` : ''}</div>
              {item.reason && <div className="muted small">{couponIssueReasonText(item.reason)}</div>}
            </td>
            <td className="num">{couponMoneyText(item.amountPerBond, item.currency)}</td>
            <td className="num">{couponQuantityText(item.quantity)}</td>
            <td className="num">{couponMoneyText(item.estimatedAmount, item.currency)}</td>
          </tr>)}</tbody>
        </table></div>
      )}
      {data.issues.length > 0 && <div role="status" className="muted small">
        <p>Ограничения покрытия расписания:</p>
        <ul>{data.issues.map((issue, index) => <li key={`${issue.isin || issue.instrumentId || 'issue'}:${issue.reason}:${index}`}>
          {issue.reason === 'snapshot_partial' ? couponIssueReasonText(issue.reason) : `${couponIssueLabel(issue)} — ${couponIssueReasonText(issue.reason)}`}
        </li>)}</ul>
      </div>}
    </>}
  </section>;
}

function PaymentTable({ account, month, items, empty, label = 'Исполненные выплаты' }: {
  account: string; month: string; items: SourceCalendarItem[]; empty: string; label?: string;
}) {
  if (!items.length) return <p>{empty}</p>;
  return <div className="table-wrap"><table className="data-table" aria-label={label}>
    <thead><tr><th>Дата (Москва)</th><th>Вид</th><th>Инструмент</th><th className="num">Сумма</th><th>Операция</th></tr></thead>
    <tbody>{items.map(item => <tr key={item.id}>
      <td>{moscowDateText(`${item.day}T00:00:00Z`)}</td><td>{operationLabel(item.type)}</td>
      <td>{item.ticker || item.figi || 'Не указан'}{item.instrumentName && <div className="muted small">{item.instrumentName}</div>}</td>
      <td className="num">{moneyText(item.amount, item.currency)}</td>
      <td><Link to={paymentJournalPath(account, item.id, month)}>В журнал</Link></td>
    </tr>)}</tbody>
  </table></div>;
}

function Totals({ totals }: { totals: { type: string; currency: string; amount: string }[] }) {
  if (!totals.length) return null;
  return <dl className="calendar-totals">{totals.map(total => <div key={`${total.type}:${total.currency}`}>
    <dt>{operationLabel(total.type)} · {total.currency}</dt><dd>{moneyText(total.amount, total.currency)}</dd>
  </div>)}</dl>;
}

function ManualCalendar({ account, month: chosenMonth, onMonthChange }: CalendarProps) {
  const [result, setResult] = useState<LedgerCalendar | null>(null);
  const [error, setError] = useState('');
  useEffect(() => {
    const controller = new AbortController();
    request<LedgerCalendar>(`/ledger-accounts/${encodeURIComponent(account)}/analytics/calendar`, { signal: controller.signal })
      .then(value => { if (!controller.signal.aborted) setResult(value); })
      .catch(() => { if (!controller.signal.aborted) setError('Не удалось загрузить выплаты ручного журнала.'); });
    return () => controller.abort();
  }, [account]);
  if (error) return <p role="alert">{error}</p>;
  if (!result) return <p role="status">Загрузка выплат…</p>;
  const latest = result.facts.map(fact => fact.cashDate.slice(0, 7)).sort().at(-1) || new Date().toISOString().slice(0, 7);
  const month = chosenMonth || latest;
  const payments: SourceCalendarItem[] = result.facts.filter(fact => fact.cashDate.startsWith(month)).map(fact => ({
    id: fact.operationId, day: fact.cashDate,
    type: fact.cashType === 'COUPON' ? 'OPERATION_TYPE_COUPON' : fact.cashType === 'DIVIDEND' ? 'OPERATION_TYPE_DIVIDEND' : fact.cashType,
    ticker: fact.instrumentTicker, instrumentName: fact.instrumentName ?? null, amount: fact.amount, currency: fact.currency,
  }));
  const totals = [...new Set(payments.map(item => `${item.type}\n${item.currency || ''}`))].map(key => {
    const [type, currency] = key.split('\n');
    return { type, currency, amount: sumDecimals(payments.filter(item => item.type === type && (item.currency || '') === currency).map(item => item.amount)) };
  });
  return <section className="card" aria-label="Календарь ручного журнала">
    <MonthControl month={month} onChange={onMonthChange} />
    <p className="muted">Только фактические операции выбранного ручного журнала. Брокерские выплаты сюда не добавляются.</p>
    <PaymentTable account={account} month={month} items={payments} empty="В этом месяце фактических выплат нет." />
    <Totals totals={totals} />
  </section>;
}
