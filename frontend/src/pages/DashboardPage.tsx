import { useEffect, useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { request } from '../api/client'
import { brokerSnapshotAvailable, onBrokerConnectionsChanged } from '../api/brokerConnections'
import type { LedgerAccount } from '../api/ledgerAnalytics'
import { useSelectedLedger } from '../SelectedLedger'
import LedgerAnalyticsPanel from './LedgerAnalyticsPanel'
import BrokerPortfolioPanel from './BrokerPortfolioPanel'

type Connection = { accountId: string; state: string }
export default function DashboardPage() {
  const [params, setParams] = useSearchParams()
  const { selected, select } = useSelectedLedger()
  const [blockedSelection, setBlockedSelection] = useState<string | null>(null)

  const [accounts, setAccounts] = useState<LedgerAccount[] | null>(null)
  const [connections, setConnections] = useState<Connection[] | null>(null)
  const [error, setError] = useState(false)
  const [connectionError, setConnectionError] = useState(false)
  const [revision, setRevision] = useState(0)
  const [refreshing, setRefreshing] = useState(false)
  useEffect(() => {
    let controller: AbortController | undefined
    const load = () => {
      controller?.abort()
      controller = new AbortController()
      const { signal } = controller
      setRefreshing(true)
      void Promise.allSettled([
        request<LedgerAccount[]>('/ledger-accounts', { signal }),
        request<Connection[]>('/broker-connections', { signal }),
      ]).then(([accountResult, connectionResult]) => {
        if (signal.aborted) return
        setAccounts(accountResult.status === 'fulfilled' ? accountResult.value : null)
        setError(accountResult.status === 'rejected')
        setConnections(connectionResult.status === 'fulfilled' ? connectionResult.value : [])
        setConnectionError(connectionResult.status === 'rejected')
        setRefreshing(false)
      })
    }
    load()
    const unsubscribe = onBrokerConnectionsChanged(load)
    return () => { controller?.abort(); unsubscribe() }
  }, [revision])
  const requestedAccount = params.get('accountId')
  const requestedBroker = params.get('broker')
  const explicit = requestedAccount !== null || requestedBroker !== null
  const conflicting = requestedAccount !== null && requestedBroker !== null
  const requested = requestedAccount ?? requestedBroker
  const available = (account: LedgerAccount) => account.mode === 'MANUAL' || !!connections?.some(c => c.accountId === account.accountId && brokerSnapshotAvailable(c.state))
  const list = accounts?.filter(available) ?? []
  const ready = accounts !== null && connections !== null
  const chosen = conflicting || !ready ? undefined : (explicit ? list.find(a => a.accountId === requested && (requestedBroker === null || a.mode === 'BROKER') && (requestedAccount === null || a.mode === 'MANUAL')) : blockedSelection ? undefined : list.find(a => a.accountId === selected) ?? (selected ? undefined : list.find(a => a.mode === 'BROKER') ?? list[0]))
  useEffect(() => {
    if (!ready || refreshing) return
    if (explicit) {
      if (chosen) select(chosen.accountId)
      return
    }
    if (selected && !list.some(a => a.accountId === selected)) {
      if (!connectionError) setBlockedSelection(selected)
      return
    }
    if (chosen) {
      select(chosen.accountId)

    }
  }, [ready, refreshing, explicit, chosen?.accountId, selected, list, select, connectionError, blockedSelection])
  return <section className="page">
    <div className="page-header"><h1 className="page-title">Дашборд</h1>
      <label className="portfolio-select">Источник портфеля: <select value={chosen?.accountId ?? ''} onChange={event => {
        const account = list.find(a => a.accountId === event.target.value)
        if (!account) return
        setBlockedSelection(null)
        select(account.accountId)
        setParams({ [account.mode === 'BROKER' ? 'broker' : 'accountId']: account.accountId })
      }}><option value="">Выберите счёт</option>{list.map(account => <option key={account.accountId} value={account.accountId}>{account.mode === 'MANUAL' ? 'Ручной' : 'Т-Инвестиции'} · {account.accountId.slice(0, 8)}</option>)}</select></label>
    </div>
    <Link className="btn btn-small" to="/legacy">Прежние портфели</Link>
    {error && <p role="alert">Не удалось загрузить счета. <button onClick={() => setRevision(x => x + 1)}>Повторить</button></p>}
    {connectionError && <p role="alert">Не удалось загрузить подключения брокера. Ручные счета доступны. <button onClick={() => setRevision(x => x + 1)}>Повторить</button></p>}
    {blockedSelection && !explicit && <p role="alert">Выбранный счёт недоступен. Выберите счёт явно.</p>}
    {!accounts && !error && <p>Загрузка счетов…</p>}
    {accounts && connections === null && <p>Загрузка подключений…</p>}
    {accounts && connections !== null && !accounts.length && <p>Счетов пока нет. <Link to="/accounts">Создать ручной счёт</Link> · <Link to="/settings">Подключить брокера</Link></p>}
    {accounts && connections !== null && accounts.length > 0 && list.length === 0 && !explicit && <p>Нет доступных счетов. <Link to="/accounts">Создать ручной счёт</Link> · <Link to="/settings">Проверить подключение</Link></p>}
    {accounts && connections !== null && explicit && !chosen && <p role="alert">Запрошенный счёт недоступен или параметры противоречат друг другу. Выберите счёт явно.</p>}
    {chosen?.mode === 'MANUAL' && <LedgerAnalyticsPanel key={chosen.accountId} view="dashboard" accountId={chosen.accountId} />}
    {chosen?.mode === 'BROKER' && !refreshing && <div key={chosen.accountId}>
      <p>Т-Инвестиции · подключён</p>
      <BrokerPortfolioPanel account={chosen.accountId} />
      <Link to="/settings">История Т-Инвестиций и настройки подключения</Link>{' · '}
      <Link to={`/accounts/${encodeURIComponent(chosen.accountId)}`}>Прежний журнал</Link>
    </div>}
  </section>
}
