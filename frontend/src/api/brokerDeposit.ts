export interface BrokerDepositDraft {
  depositId: string
  accountId: string
  endpoint: string
  permit: string
  proof: string
}

export class BrokerDepositError extends Error {
  readonly kind: 'NOT_SENT' | 'REJECTED' | 'UNCONFIRMED'
  constructor(kind: BrokerDepositError['kind'], message: string) {
    super(message)
    this.kind = kind
  }
}

/** Do not use the portfolio fetch wrapper: the broker token must not pass through portfolio. */
export async function submitBrokerDeposit(draft: BrokerDepositDraft, token: string, signal?: AbortSignal, send = fetch) {
  let endpoint: URL
  try {
    endpoint = new URL(draft.endpoint)
    if (endpoint.protocol !== 'https:' || endpoint.username || endpoint.password || endpoint.search || endpoint.hash
        || endpoint.pathname !== '/credential-deposit' || endpoint.origin === globalThis.location?.origin) throw new Error()
  } catch {
    throw new BrokerDepositError('NOT_SENT', 'Некорректный адрес защищённой передачи.')
  }
  signal?.throwIfAborted()
  let response: Response
  try {
    response = await send(endpoint, {
      method: 'POST', credentials: 'omit', redirect: 'error', cache: 'no-store', referrerPolicy: 'no-referrer',
      headers: { Authorization: `Bearer ${draft.permit}`, 'X-Deposit-Session': draft.proof, 'Content-Type': 'application/octet-stream' },
      body: token, signal,
    })
  } catch {
    throw new BrokerDepositError('UNCONFIRMED', 'Передача токена не подтверждена.')
  }
  if ([400, 403, 404, 405, 413, 415].includes(response.status)) {
    throw new BrokerDepositError('REJECTED', 'Защищённый приёмник отклонил передачу.')
  }
  if (response.status !== 204) throw new BrokerDepositError('UNCONFIRMED', 'Передача токена не подтверждена.')
}
