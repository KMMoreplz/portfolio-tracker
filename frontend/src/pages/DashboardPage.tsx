import { useCallback, useState } from 'react';
import { Link } from 'react-router-dom';
import AccountSelector from '../components/AccountSelector';
import { useSelectedLedger } from '../SelectedLedger';
import LedgerAnalyticsPanel from './LedgerAnalyticsPanel';
import BrokerPortfolioPanel, { portfolioErrorText } from './BrokerPortfolioPanel';
import BrokerAnalyticsPanel, { type AnalyticsPanelState } from './BrokerAnalyticsPanel';

function BrokerDashboard({ account }: { account: string }) {
  const [state, setState] = useState<AnalyticsPanelState>({ data: null, loading: true, error: '' });
  const [refreshToken, setRefreshToken] = useState(0);
  const onState = useCallback((next: AnalyticsPanelState) => setState(next), []);
  // Состав и аналитика берутся из одного ответа аналитики: один снимок брокера на кадр.
  const portfolioError = state.error || (state.data && !state.data.portfolio ? portfolioErrorText : '');
  return <div>
    <section className="card">
      <h2 className="card-title">Текущий состав Т-Инвестиций</h2>
      <p className="muted">Снимок брокера. Операции за выбранный период сохранены отдельно и не создают ручные проводки.</p>
      <BrokerPortfolioPanel account={account} snapshot={state.data?.portfolio ?? null}
        loading={state.loading} error={portfolioError}
        onRefresh={() => setRefreshToken(value => value + 1)} />
      <Link className="btn btn-small" to={`/accounts/${encodeURIComponent(account)}`}>Операции и выплаты</Link>{' '}
      <Link className="btn btn-small" to={`/calendar?accountId=${encodeURIComponent(account)}`}>Календарь выплат</Link>
    </section>
    <BrokerAnalyticsPanel account={account} refreshToken={refreshToken} onState={onState} />
  </div>;
}

export default function DashboardPage() {
  const { selected, selectedAccount, sourceKey, loaded, accounts, selectionError } = useSelectedLedger();
  return <section className="page">
    <div className="page-header"><h1 className="page-title">Главная</h1></div>
    <AccountSelector />
    {!loaded && <p>Загрузка счетов…</p>}
    {loaded && !accounts.length && <p>Счетов пока нет. <Link to="/accounts">Создать ручной счёт</Link> · <Link to="/settings">Подключить Т-Инвестиции</Link></p>}
    {loaded && accounts.length > 0 && !selected && !selectionError && <p>Выберите счёт, чтобы увидеть его данные.</p>}
    {selectedAccount?.mode === 'MANUAL' && <LedgerAnalyticsPanel key={sourceKey} view="dashboard" accountId={selectedAccount.accountId} />}
    {selectedAccount?.mode === 'BROKER' && <BrokerDashboard key={sourceKey} account={selected} />}
  </section>;
}
