import { useLocation, useNavigate } from 'react-router-dom';
import { accountLabel, useSelectedLedger } from '../SelectedLedger';
import { calendarMonth } from '../pages/paymentJournal';

export default function AccountSelector() {
  const location = useLocation();
  const navigate = useNavigate();
  const { accounts, connections, selected, selectedAccount, loading, select } = useSelectedLedger();
  const change = (id: string) => {
    select(id);
    if (!id) return;
    if (location.pathname.startsWith('/accounts')) {
      navigate(`/accounts/${encodeURIComponent(id)}`);
    } else if (location.pathname === '/') {
      navigate(`/?accountId=${encodeURIComponent(id)}`);
    } else if (location.pathname === '/calendar') {
      // Switching accounts preserves the selected month and never carries over a payment operationId.
      const params = new URLSearchParams({ accountId: id });
      const month = calendarMonth(new URLSearchParams(location.search).get('month'));
      if (month) params.set('month', month);
      navigate(`/calendar?${params.toString()}`);
    } else if (location.pathname === '/rebalance') {
      navigate(`/rebalance?accountId=${encodeURIComponent(id)}`);
    } else if (location.pathname.startsWith('/security/') && location.search) {
      const params = new URLSearchParams(location.search);
      params.delete('broker');
      params.set('accountId', id);
      navigate(`${location.pathname}?${params.toString()}`, { replace: true });
    }
  };
  return <div className="header-account" aria-label="Выбор счёта">
    <label className="header-account-label">
      <span className="header-account-caption">Счёт</span>
      <select
        aria-label="Текущий счёт"
        value={selected}
        disabled={loading || !accounts.length}
        onChange={event => change(event.target.value)}
      >
        {!accounts.length && <option value="">{loading ? 'Загрузка…' : 'Нет счетов'}</option>}
        {accounts.length > 0 && !selected && <option value="">Выберите счёт</option>}
        {accounts.map(account => <option key={account.accountId} value={account.accountId}>
          {accountLabel(account, connections.find(connection => connection.accountId === account.accountId), accounts)}
        </option>)}
      </select>
    </label>
    {selectedAccount && (
      <span
        className={`header-mode-badge${selectedAccount.mode === 'BROKER' ? ' is-broker' : ''}`}
        title={selectedAccount.mode === 'BROKER' ? 'Брокерский счёт доступен только для чтения' : 'Счёт ручного журнала'}
      >
        {selectedAccount.mode === 'BROKER' ? 'Только чтение' : 'Ручной'}
      </span>
    )}
    {loading && accounts.length > 0 && <span className="header-account-status">Обновление…</span>}
  </div>;
}
