import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { useLocation } from 'react-router-dom';
import { request } from './api/client';
import { useAuth } from './auth/AuthContext';
import type { LedgerAccount } from './api/ledgerAnalytics';
import { brokerSnapshotAvailable, onBrokerConnectionsChanged, type BrokerConnection } from './api/brokerConnections';

type Selection = {
  accounts: LedgerAccount[];
  connections: BrokerConnection[];
  selected: string;
  selectedAccount?: LedgerAccount;
  selectedConnection?: BrokerConnection;
  sourceKey: string;
  loaded: boolean;
  loading: boolean;
  error: string;
  selectionError: string;
  select: (id: string) => void;
  refresh: () => Promise<void>;
};

const SelectedLedger = createContext<Selection>({
  accounts: [], connections: [], selected: '', sourceKey: '', loaded: false, loading: true,
  error: '', selectionError: '', select: () => {}, refresh: () => Promise.resolve(),
});

export function accountLabel(account: LedgerAccount, connection?: BrokerConnection, accounts: LedgerAccount[] = []) {
  const mask = `…${account.accountId.slice(-4)}`;
  if (account.mode === 'BROKER') {
    const environment = connection?.environment === 'SANDBOX' ? 'Песочница' : 'Боевой контур';
    return `Т-Инвестиции · ${environment} · ${mask}`;
  }
  const sameType = accounts.filter(candidate => candidate.mode === 'MANUAL');
  const number = sameType.findIndex(candidate => candidate.accountId === account.accountId) + 1;
  return `Ручной счёт ${sameType.length > 1 ? number : ''} · ${mask}`.replace('  ·', ' ·');
}

function requestedAccount(pathname: string, search: string) {
  const params = new URLSearchParams(search);
  const pathMatch = pathname.match(/^\/accounts\/([^/]+)/);
  if (pathMatch) {
    try { return { id: decodeURIComponent(pathMatch[1]), error: '' }; }
    catch { return { id: '', error: 'В адресе указан некорректный идентификатор счёта.' }; }
  }
  if (!['/', '/calendar', '/rebalance'].includes(pathname) && !pathname.startsWith('/security/')) return { id: '', error: '' };
  const broker = params.get('broker') || '';
  const accountId = params.get('accountId') || '';
  if (broker && accountId && broker !== accountId) return { id: '', error: 'В адресе указаны разные счета. Выберите счёт заново.' };
  return { id: accountId || broker, error: '' };
}

export function SelectedLedgerProvider({ children }: { children: ReactNode }) {
  const location = useLocation();
  const { user } = useAuth();
  const storageKey = `ledger-account:${user?.id ?? 'anonymous'}`;
  const [accounts, setAccounts] = useState<LedgerAccount[]>([]);
  const [connections, setConnections] = useState<BrokerConnection[]>([]);
  const [selected, setSelected] = useState(() => {
    try { return sessionStorage.getItem(storageKey) ?? ''; } catch { return ''; }
  });
  const [loaded, setLoaded] = useState(false);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [selectionError, setSelectionError] = useState('');
  const generation = useRef(0);
  const abort = useRef<AbortController | null>(null);
  const blockedDefault = useRef(false);

  // Refresh uses one request generation and derives availability from the response it actually received.
  const refreshState = useCallback(() => {
    const current = ++generation.current;
    abort.current?.abort();
    const controller = new AbortController();
    abort.current = controller;
    setLoading(true);
    setError('');
    return Promise.allSettled([
      request<BrokerConnection[]>('/broker-connections', { signal: controller.signal }),
      request<LedgerAccount[]>('/ledger-accounts', { signal: controller.signal }),
    ]).then(([brokerResult, accountResult]) => {
      if (generation.current !== current || controller.signal.aborted) return;
      const nextConnections = brokerResult.status === 'fulfilled' ? brokerResult.value : null;
      if (nextConnections) setConnections(nextConnections);
      if (accountResult.status === 'fulfilled') {
        const available = connectionsFor(nextConnections ?? []);
        setAccounts(previous => accountResult.value.filter(account => account.mode !== 'BROKER'
          || (nextConnections ? available.has(account.accountId) : previous.some(old => old.accountId === account.accountId))));
      }
      if (brokerResult.status === 'rejected' || accountResult.status === 'rejected') {
        setError('Не удалось полностью обновить список счетов. Повторите после восстановления соединения.');
      }
      setLoaded(true);
      setLoading(false);
    });
  }, []);

  useEffect(() => {
    refreshState();
    return onBrokerConnectionsChanged(refreshState);
  }, [refreshState]);
  useEffect(() => () => abort.current?.abort(), []);
  useEffect(() => {
    if (!loaded) return;
    try {
      if (selected) sessionStorage.setItem(storageKey, selected);
      else sessionStorage.removeItem(storageKey);
    } catch { /* Storage is optional; server-side authorization remains mandatory. */ }
  }, [loaded, selected, storageKey]);

  const availableIds = useMemo(() => new Set(accounts.map(account => account.accountId)), [accounts]);
  useEffect(() => {
    if (!loaded) return;
    const requested = requestedAccount(location.pathname, location.search);
    if (requested.error) {
      blockedDefault.current = true;
      setSelected('');
      setSelectionError(requested.error);
      return;
    }
    if (requested.id) {
      if (availableIds.has(requested.id)) {
        setSelected(requested.id);
        setSelectionError('');
        blockedDefault.current = false;
      } else {
        setSelected('');
        setSelectionError('Указанный счёт не найден или больше недоступен. Данные другого счёта не показаны.');
        blockedDefault.current = true;
      }
      return;
    }
    if (selected) {
      if (availableIds.has(selected)) {
        setSelectionError('');
        return;
      }
      setSelected('');
      setSelectionError('Выбранный счёт больше недоступен. Выберите другой счёт явно.');
      blockedDefault.current = true;
      return;
    }
    if (blockedDefault.current) return;
    const first = accounts.find(account => account.mode === 'BROKER') || accounts[0];
    if (first) setSelected(first.accountId);
  }, [accounts, availableIds, loaded, location.pathname, location.search, selected]);

  const selectedAccount = accounts.find(account => account.accountId === selected);
  const selectedConnection = connections.find(connection => connection.accountId === selected && brokerSnapshotAvailable(connection.state));
  const sourceKey = selectedConnection ? `${selected}:${selectedConnection.selection || ''}:${selectedConnection.state}` : selected;
  const select = useCallback((id: string) => {
    blockedDefault.current = false;
    setSelectionError('');
    setSelected(id);
  }, []);

  const value = useMemo<Selection>(() => ({
    accounts, connections, selected, selectedAccount, selectedConnection, sourceKey, loaded, loading, error, selectionError,
    select, refresh: refreshState,
  }), [accounts, connections, selected, selectedAccount, selectedConnection, sourceKey, loaded, loading, error, selectionError, select, refreshState]);
  return <SelectedLedger.Provider value={value}>{children}</SelectedLedger.Provider>;
}

function connectionsFor(connections: BrokerConnection[]) {
  return new Map(connections.filter(connection => brokerSnapshotAvailable(connection.state)).map(connection => [connection.accountId, connection]));
}

export function useSelectedLedger() {
  return useContext(SelectedLedger);
}
