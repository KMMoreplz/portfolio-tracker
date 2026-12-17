import { request } from './client.ts'

export type BrokerImportSummary = {
  runId: string
  generation: number
  status: string
  reason: string
  sourceStep: string
  reviewedThrough: number
  reviewedPending: number
  reviewedConflicts: number
}

export type BrokerReconciliationSummary = {
  status: string
  reason: string
  compared: number
  mismatches: number
  lastSuccess: string | null
}

export type BrokerSummary = {
  broker: string
  environment: 'SANDBOX' | 'PRODUCTION' | string
  externalAccountRef: string | null
  connectionState: string | null
  latestRun: BrokerImportSummary | null
  reconciliation: BrokerReconciliationSummary | null
  rebalanceBlockedReason: string | null
}

export type LedgerPositionOverview = {
  instrumentId: number
  ticker: string
  name: string
  currency: string
  bond: boolean
  status: string
  quantityStatus: 'ESTABLISHED' | 'PARTIAL_HISTORY' | 'BEFORE_OPENING' | 'CONFLICT' | string
  quantity: string | null
  confirmedQuantity: string | null
  incompletenessReason: string | null
  openingEventId: string | null
  openingAsOf: string | null
  activeAdjustmentsCount: number
}

export type LedgerCashBalance = {
  currency: string
  status: string
  confirmedTotal: string | null
  knownSubtotal: string | null
}

export type LedgerAccountOverview = {
  accountId: string
  mode: 'MANUAL' | 'BROKER'
  firstFactDay: string | null
  operationsCount: number
  openConflictsCount: number
  broker: BrokerSummary | null
  positions: LedgerPositionOverview[]
  cash: LedgerCashBalance[]
}

export type LedgerOperationItem = {
  id: string
  kind: string
  source: 'MANUAL' | 'BROKER'
  status: string
  recordedAt: string
  effectiveDate: string | null
  instrumentId: number | null
  ticker: string | null
  instrumentName: string | null
  quantity: string | null
  unitPrice: string | null
  priceCurrency: string | null
  cashCurrency: string | null
  cashAmount: string | null
  cashDate: string | null
  feeCurrency: string | null
  feeAmount: string | null
  feeTreatment: string | null
  taxCurrency: string | null
  taxAmount: string | null
  taxTreatment: string | null
  superseded: boolean
  rootOperationId: string
  latestVersionId: string
  disputed: boolean
}

export type CreateManualOperationRequest = {
  kind: string
  commandId?: string
  date: string
  currency: string
  amount?: string
  instrumentId?: number
  ticker?: string
  instrumentName?: string
  isin?: string
  quantity?: string
  unitPrice?: string
  priceCurrency?: string
  feeAmount?: string
  feeCurrency?: string
  feeTreatment?: 'INCLUDED_IN_CASH' | 'SEPARATE'
  taxAmount?: string
  taxCurrency?: string
  taxTreatment?: 'INCLUDED_IN_CASH' | 'SEPARATE'
  provenance?: string
}

export type ConflictObservationBrief = {
  id: string
  externalAccountRef: string
  method: string
  sourceStatus: string | null
  sourceTimeText: string | null
  receivedAt: string
  originalPaymentCurrency: string | null
  originalPaymentText: string | null
  externalRefs: { role: string; value: string }[]
}

export type ConflictCandidate = {
  operationId: string
  kind: string
  source: string
  effectiveDate: string | null
  ticker: string | null
  currency: string | null
  cashAmount: string | null
  quantity: string | null
}

export type ConflictDecision = {
  decisionId: string
  status: 'PARTIAL' | 'CONFLICT' | 'UNSUPPORTED' | string
  resolved: boolean
  resolvable: boolean
  basis: string
  decidedAt: string
  conflictingComponent: string | null
  operationId: string | null
  gapCurrency: string | null
  gapInstrumentId: number | null
  gapTicker: string | null
  gapFrom: string | null
  affectedSummary: string
  observation: ConflictObservationBrief
  candidates: ConflictCandidate[]
  resolution: {
    decisionId: string
    observationId: string
    operationId: string
    basis: string
    decidedAt: string
  } | null
}

export type ConflictsView = {
  accountId: string
  mode: 'MANUAL' | 'BROKER'
  openCount: number
  decisions: ConflictDecision[]
  importConflicts: { runId: string; digest: string; summary: string }[]
}

export function createManualLedgerAccount() {
  return request<{ accountId: string; mode: 'MANUAL' }>('/ledger-accounts', {
    method: 'POST',
    body: { mode: 'MANUAL' },
  })
}

export function getLedgerAccountOverview(accountId: string, signal?: AbortSignal) {
  return request<LedgerAccountOverview>(`/ledger-accounts/${encodeURIComponent(accountId)}`, { signal })
}

export function getLedgerAccountOperations(accountId: string, signal?: AbortSignal, operationId?: string) {
  const query = operationId ? `?${new URLSearchParams({ operationId })}` : ''
  return request<LedgerOperationItem[]>(`/ledger-accounts/${encodeURIComponent(accountId)}/operations${query}`, { signal })
}

export function createManualLedgerOperation(accountId: string, payload: CreateManualOperationRequest) {
  return request<{ operationId: string; instrumentId: number | null }>(
    `/ledger-accounts/${encodeURIComponent(accountId)}/operations`,
    { method: 'POST', body: payload },
  )
}

export function cancelManualTradeRevision(
  accountId: string,
  rootOperationId: string,
  expectedVersion: string,
  reason: string,
) {
  return request<{ versionId: string }>(
    `/ledger-accounts/${encodeURIComponent(accountId)}/operations/${encodeURIComponent(rootOperationId)}/revisions`,
    {
      method: 'POST',
      body: {
        commandId: crypto.randomUUID(),
        expectedVersion,
        action: 'CANCEL',
        reason,
      },
    },
  )
}

export function adjustLedgerPosition(
  accountId: string,
  instrumentId: number,
  payload: {
    operationId: string
    expectedQuantity: string
    quantity: string
    reason: string
    provenance: string
  },
) {
  return request<{ eventId: string }>(
    `/ledger-accounts/${encodeURIComponent(accountId)}/positions/${instrumentId}/adjustments`,
    {
      method: 'POST',
      body: { commandId: crypto.randomUUID(), ...payload },
    },
  )
}

export function getLedgerAccountConflicts(accountId: string, signal?: AbortSignal) {
  return request<ConflictsView>(`/ledger-accounts/${encodeURIComponent(accountId)}/conflicts`, { signal })
}

export function resolveLedgerConflict(
  accountId: string,
  decisionId: string,
  payload: { operationId: string; basis: string; observationId?: string },
) {
  return request<{ resolutionDecisionId: string; resolvedConflictId: string; operationId: string; status: string }>(
    `/ledger-accounts/${encodeURIComponent(accountId)}/conflicts/${encodeURIComponent(decisionId)}/resolve`,
    { method: 'POST', body: payload },
  )
}
