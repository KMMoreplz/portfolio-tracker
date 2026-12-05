/** Типы REST API portfolio-service и market-data-service. */

export interface TokenResponse {
  accessToken: string
  tokenType: string
  expiresInSeconds: number
  userId: number
  email: string
}

export interface AuthUser {
  id: number
  email: string
}

export interface Portfolio {
  id: number
  name: string
  baseCurrency: string
  createdAt: string
}

export type QuoteFreshness = 'FRESH' | 'STALE' | 'UNAVAILABLE'

export interface PositionMetrics {
  ticker: string
  instrumentName: string | null
  quantity: number
  averagePrice: number
  currentPrice: number | null
  priceSource: string | null
  priceStatus: QuoteFreshness
  priceAsOf: string | null
  priceCapturedAt: string | null
  currency: string
  value: number | null
  cost: number
  profit: number | null
  profitPercent: number | null
  weightPercent: number | null
  valueInBase: number | null
  costInBase: number | null
}

export interface Metrics {
  portfolioId: number
  portfolioName: string
  baseCurrency: string
  valuationStatus: QuoteFreshness
  totalValue: number | null
  totalCost: number | null
  profit: number | null
  profitPercent: number | null
  dividendsReceived: number | null
  positions: PositionMetrics[]
  calculatedAt: string
}

export type HistoryGapReason = 'HOLDING_UNVERIFIED' | 'PRICE_UNAVAILABLE' | 'VALUATION_FX_UNAVAILABLE' | 'CASH_FLOW_FX_UNAVAILABLE'

export interface ValueHistoryPoint {
  date: string
  totalValue: number | null
  invested: number | null
  gaps: { ticker: string; reason: HistoryGapReason }[]
  bondObservations: string[]
}

export interface ValueHistory {
  portfolioId: number
  baseCurrency: string
  priceSource: string
  points: ValueHistoryPoint[]
}

export type TransactionType = 'BUY' | 'SELL' | 'DIVIDEND'

export interface Transaction {
  id: number
  portfolioId: number
  type: TransactionType
  ticker: string
  quantity: number
  price: number
  commission: number
  currency: string
  executedAt: string
}

export interface TransactionRequest {
  type: TransactionType
  ticker: string
  quantity: string
  price: string
  commission?: string
  currency?: string
  executedAt?: string
  instrumentName?: string
}

export interface Security {
  id: number
  ticker: string
  name: string
  currency: string
  isin: string | null
  createdAt: string
}

export interface DividendCalendarItem {
  ticker: string
  instrumentName: string | null
  quantity: number
  exDate: string | null
  paymentDate: string
  amountPerShare: number
  currency: string | null
  payout: number
  payoutInBase: number | null
  source: string | null
}

export interface DividendCalendar {
  portfolioId: number
  baseCurrency: string
  marketDataAvailable: boolean
  items: DividendCalendarItem[]
}

export interface Settings {
  priceAlertThreshold: number | null
  telegramLinkCode: string | null
  telegramLinkCodeExpiresAt: string | null
}

export interface Quote {
  ticker: string
  price: number
  currency: string
  quotedAt: string
  source: string
  cached: boolean
  capturedAt: string
  freshness: QuoteFreshness
}

export interface QuoteCandle {
  date: string
  open: number | null
  high: number | null
  low: number | null
  close: number | null
  volume: number | null
  valuationPrice: number
  currency: string
  observedAt: string | null
}

export interface Dividend {
  ticker: string
  declaredDate: string | null
  exDate: string | null
  recordDate: string | null
  paymentDate: string | null
  amountPerShare: number
  currency: string | null
  regularity: string | null
  type: string | null
  status: string
  source: string | null
}

export interface Dividends {
  ticker: string
  source: string | null
  upcoming: Dividend[]
  past: Dividend[]
}

export interface NewsItem {
  tickers: string[]
  title: string
  url: string | null
  summary: string | null
  publishedAt: string
  feed: string | null
}
