export interface BrokerDepositDraft {
  depositId: string
  accountId: string
  endpoint: string
  permit: string
  proof: string
}

/** Do not use the portfolio fetch wrapper: the broker token must not pass through portfolio. */
export async function submitBrokerDeposit(draft: BrokerDepositDraft, token: string, signal?: AbortSignal, send = fetch) {
  let endpoint: URL
  try {
    endpoint = new URL(draft.endpoint)
    if (endpoint.protocol !== 'https:' || endpoint.username || endpoint.password || endpoint.search || endpoint.hash
        || endpoint.pathname !== '/credential-deposit') throw new Error()
  } catch {
    throw new Error('Некорректный адрес защищённой передачи.')
  }
  try {
    const response = await send(endpoint, {
      method: 'POST', credentials: 'omit', redirect: 'error', cache: 'no-store', referrerPolicy: 'no-referrer',
      headers: { Authorization: `Bearer ${draft.permit}`, 'X-Deposit-Session': draft.proof, 'Content-Type': 'application/octet-stream' },
      body: token, signal,
    })
    if (response.status !== 204) throw new Error()
  } catch {
    throw new Error('Передача токена не подтверждена.')
  }
}
