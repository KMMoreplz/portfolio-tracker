import { Link } from 'react-router-dom';
import AccountSelector from '../components/AccountSelector';
import { useSelectedLedger } from '../SelectedLedger';
import LedgerAnalyticsPanel from './LedgerAnalyticsPanel';
import BrokerPortfolioPanel from './BrokerPortfolioPanel';

export default function DashboardPage() {
  const { selected, selectedAccount, sourceKey, loaded, accounts, selectionError } = useSelectedLedger();
  return <section className="page">
    <div className="page-header"><h1 className="page-title">Главная</h1></div>
    <AccountSelector />
    {!loaded && <p>Загрузка счетов…</p>}
    {loaded && !accounts.length && <p>Счетов пока нет. <Link to="/accounts">Создать ручной счёт</Link> · <Link to="/settings">Подключить Т-Инвестиции</Link></p>}
    {loaded && accounts.length > 0 && !selected && !selectionError && <p>Выберите счёт, чтобы увидеть его данные.</p>}
    {selectedAccount?.mode === 'MANUAL' && <LedgerAnalyticsPanel key={sourceKey} view="dashboard" accountId={selectedAccount.accountId} />}
    {selectedAccount?.mode === 'BROKER' && <div key={sourceKey}>
      <section className="card">
        <h2 className="card-title">Текущий состав Т-Инвестиций</h2>
        <p className="muted">Снимок брокера. Операции за выбранный период сохранены отдельно и не создают ручные проводки.</p>
        <BrokerPortfolioPanel account={selected} />
        <Link className="btn btn-small" to={`/accounts/${encodeURIComponent(selected)}`}>Операции и выплаты</Link>{' '}
        <Link className="btn btn-small" to={`/calendar?accountId=${encodeURIComponent(selected)}`}>Календарь выплат</Link>
      </section>
    </div>}
  </section>;
}
