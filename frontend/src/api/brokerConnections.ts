export type BrokerConnection = {
  accountId: string; state: string; provider: string; environment: string; selection: string | null;
  available: boolean; unavailableReason: string | null; lastPortfolioAt: string | null;
  lastSynchronization: string | null; historyFrom: string | null; historyTo: string | null;
};
export type ImportView = {
  runId: string | null; status: string; stage: string; reason: string | null;
  fetched: number; staged: number; published: number; received: number; observed: number;
  applied: number; pending: number; rejected: number; retryable: boolean; reconciliation: unknown;
  lastSynchronization: string | null; from: string | null; to: string | null;
};
export type ImportedObservation = {
  id: string; type: string | null; sourceStatus: string | null; sourceTime: string | null;
  figi: string | null; ticker: string | null; instrumentName: string | null;
  quantity: string | null; unitPrice: string | null; priceCurrency: string | null;
  paymentAmount: string | null; paymentCurrency: string | null; applied: boolean;
};
export type ImportedObservations = {
  items: ImportedObservation[]; hasMore: boolean; total: number; executed: number; canceled: number; filtered: number;
};
export type SourceCalendarItem = {
  id: string; day: string; type: string; ticker: string | null; instrumentName: string | null; figi?: string | null;
  amount: string | null; currency: string | null;
};
export type SourceCalendar = {
  month: string; payments: SourceCalendarItem[]; taxes: SourceCalendarItem[];
  totals: { type: string; currency: string; amount: string }[]; lastSynchronization: string | null;
};

const channelName = 'pt:broker-connections-changed'

export const brokerSnapshotAvailable = (state: string) => state === 'ACTIVE' || state === 'SNAPSHOT_ONLY'

/** A notification only: each tab must re-read its own authorised state from the server. */
export function brokerConnectionsChanged() {
  const channel = new BroadcastChannel(channelName)
  channel.postMessage(null)
  channel.close()
}

export function onBrokerConnectionsChanged(refresh: () => void) {
  const channel = new BroadcastChannel(channelName)
  channel.addEventListener('message', refresh)
  window.addEventListener('focus', refresh)
  return () => {
    channel.close()
    window.removeEventListener('focus', refresh)
  }
}
