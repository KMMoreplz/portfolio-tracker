export function calendarMonth(value: string | null) {
  return value && /^\d{4}-(0[1-9]|1[0-2])$/.test(value) ? value : '';
}

export function calendarPath(account: string, month: string) {
  const params = new URLSearchParams({ accountId: account });
  if (month) params.set('month', month);
  return `/calendar?${params}`;
}

export function paymentJournalPath(account: string, operationId: string, month: string) {
  return `/accounts/${encodeURIComponent(account)}?${new URLSearchParams({ operationId, month })}`;
}

export function journalPayment(params: URLSearchParams) {
  const id = params.get('operationId');
  return id && /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(id)
    ? { id, month: calendarMonth(params.get('month')) }
    : null;
}
