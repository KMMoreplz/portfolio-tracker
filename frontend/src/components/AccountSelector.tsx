import { Link, useLocation, useNavigate } from 'react-router-dom';
import { accountLabel, useSelectedLedger } from '../SelectedLedger';

export default function AccountSelector({ compact = false }: { compact?: boolean }) {
  const location = useLocation();
  const navigate = useNavigate();
  const { accounts, connections, selected, selectedAccount, loading, error, selectionError, select } = useSelectedLedger();
  const change = (id: string) => {
    select(id);
    if (!id) return;
    if (location.pathname.startsWith('/accounts')) navigate(`/accounts/${encodeURIComponent(id)}`);
    else if (location.pathname === '/') navigate(`/?accountId=${encodeURIComponent(id)}`);
    else if (location.pathname === '/calendar') navigate(`/calendar?accountId=${encodeURIComponent(id)}`);
    else if (location.pathname === '/rebalance') navigate(`/rebalance?accountId=${encodeURIComponent(id)}`);
  };
  return <section className={`card account-selector${compact ? ' compact' : ''}`} aria-label="Выбор счёта">
    <label className="portfolio-select">Счёт:{' '}
      <select aria-label="Текущий счёт" value={selected} disabled={loading || !accounts.length} onChange={event => change(event.target.value)}>
        {!selected && <option value="">Выберите счёт</option>}
        {accounts.map(account => <option key={account.accountId} value={account.accountId}>
          {accountLabel(account, connections.find(connection => connection.accountId === account.accountId), accounts)}
        </option>)}
      </select>
    </label>
    {selectedAccount && <span className="muted small">{selectedAccount.mode === 'BROKER' ? 'Только чтение' : 'Ручное редактирование'}</span>}
    {loading && <span className="muted small">Обновление…</span>}
    {(selectionError || error) && <p role="alert" className="error-text">{selectionError || error}</p>}
    {selected && <nav className="account-links" aria-label="Разделы выбранного счёта">
      <Link className="btn btn-small" to={`/?accountId=${encodeURIComponent(selected)}`}>Главная</Link>{' '}
      <Link className="btn btn-small" to={`/accounts/${encodeURIComponent(selected)}`}>Журнал</Link>{' '}
      <Link className="btn btn-small" to={`/calendar?accountId=${encodeURIComponent(selected)}`}>Календарь</Link>{' '}
      <Link className="btn btn-small" to={`/rebalance?accountId=${encodeURIComponent(selected)}`}>Ребалансировка</Link>
    </nav>}
  </section>;
}
