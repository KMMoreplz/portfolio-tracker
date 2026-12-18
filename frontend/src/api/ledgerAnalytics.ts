export type LedgerAccount = { accountId: string; mode: 'MANUAL' | 'BROKER' }
export type LedgerPosition = { instrumentId: number; ticker: string; quantity: string; costBasis: string | null;
  nominal: string | null; nominalCurrency: string | null; cleanTradeBasis: string | null;
  paidAccruedInterest: string | null }
export type NativeMoney = Record<string, string>
export type LedgerSummary = {
  status: string; reasons: string[]; currency: string; asOf: string; firstFactDay: string | null;
  costBasis: string | null; realizedPnl: string | null; unrealizedPnl: string | null; valuationReason: string | null;
  priceEffect: string | null; fxEffect: string | null;
  realizedPriceEffect: string | null; realizedFxEffect: string | null;
  unrealizedPriceEffect: string | null; unrealizedFxEffect: string | null;
  cashFxEffect: string | null;
  positions: LedgerPosition[]; cash: NativeMoney; fees: NativeMoney; taxes: NativeMoney; payoutCredits: NativeMoney;
  grossPayouts: NativeMoney; netPayouts: NativeMoney; accruedInterest: NativeMoney; principalCredits: NativeMoney;
}
export type LedgerHistoryPoint = { date: string; value: string | null; reason: string | null }
export type LedgerHistory = { currency: string; zone: string; points: LedgerHistoryPoint[] }
export type LedgerXirr = { status: string; reason: string | null; mode: string; from: string; through: string;
  currency: string; method: string; annualRate: string | null }
export type LedgerBenchmarkPoint = { date: string; value: string }
export type LedgerBenchmark = { status: string; reason: string | null; series: string; source: string;
  currency: string; method: string; from: string; through: string;
  suggestedFrom?: string | null; suggestedThrough?: string | null;
  indexAnnualRate?: string | null; indexResidual?: string | null; deltaPercentagePoints?: string | null;
  points?: LedgerBenchmarkPoint[] | null; portfolio: LedgerXirr }
export type LedgerCalendar = { status: string; announcementsAvailable: boolean;
  cutoffTimeAvailable: boolean; cutoffCeilingReason: string | null;
  facts: { operationId: string; cashType: string; cashDate: string; currency: string; amount: string;
    instrumentTicker: string | null; instrumentName?: string | null; matchStatus: string | null; matchedRecordDate: string | null }[];
  announcements: { kind: string; ticker: string; declaredDate: string; lastBuyDate: string | null; recordDate: string | null;
    paymentDate: string | null; amountPerShare: string | null; currency: string | null; source: string;
    entitlementQuantity: string | null; entitlementReason: string | null;
    matchStatus: string | null; matchedOperationId: string | null; matchedCashDate: string | null; matchedAmount: string | null }[];
  forecast: { ticker: string; from: string; through: string; currency: string; estimate: string; assumptions: string }[];
}

export function payoutMatchLabel(status: string | null): string {
  const labels: Record<string, string> = {
    matched: 'Сопоставлено с объявлением (без повторного учёта)',
    credited: 'Уже зачислено (без повторного учёта)',
    unattributed: 'Бумага не указана',
    unmatched: 'Объявление не найдено',
    ambiguous_match: 'Неоднозначное совпадение дат',
  }
  return status == null ? '' : (labels[status] ?? status)
}

export function ledgerDecimal(value: string | null, currency?: string | null): string {
  if (value == null) return 'Недоступно'
  const [whole, fraction] = value.split('.')
  const amount = whole.replace(/\B(?=(\d{3})+(?!\d))/g, ' ') + (fraction ? ',' + fraction : '')
  return currency ? `${amount} ${currency}` : amount
}

function toFiniteNumber(value: string | null | undefined): number | null {
  if (value == null) return null
  const n = Number(value)
  return Number.isFinite(n) ? n : null
}

export function ledgerChartPoints(points: LedgerHistoryPoint[]) {
  return points.map(point => ({ ...point, chartValue: toFiniteNumber(point.value) }))
}

export function ledgerAnalyticsQuery(from: string, through: string, extra?: Record<string, string | boolean | undefined>) {
  const params = new URLSearchParams({ from, through })
  if (extra) {
    for (const [key, value] of Object.entries(extra)) {
      if (value === undefined || value === false) continue
      params.set(key, value === true ? 'true' : value)
    }
  }
  return params.toString()
}

export function ledgerComparisonChartPoints(
  historyPoints: LedgerHistoryPoint[],
  benchmarkPoints?: LedgerBenchmarkPoint[] | null,
) {
  const byDate = new Map((benchmarkPoints ?? []).map(point => [point.date, point.value]))
  return historyPoints.map(point => {
    const benchmarkValue = byDate.get(point.date) ?? null
    return {
      ...point,
      chartValue: toFiniteNumber(point.value),
      benchmarkValue,
      benchmarkChartValue: toFiniteNumber(benchmarkValue),
    }
  })
}

export function ledgerReason(reason: string | null): string {
  const reasons: Record<string, string> = {
    account_history_unconfirmed: 'Полнота брокерской истории не доказана.',
    incomplete_history: 'Нет подтверждённой полной истории.',
    before_history: 'Дата раньше первой подтверждённой записи.',
    before_opening: 'Дата раньше подтверждённого начального среза.',
    unknown_start: 'Не доказан пустой старт на выбранную дату.',
    unconfirmed_start: 'Нет подтверждённой оценки на начало периода.',
    unconfirmed_end: 'Нет подтверждённой оценки на конец периода.',
    missing_close: 'Нет подтверждённой цены на дату.',
    missing_fx: 'Нет применимого курса на дату.',
    missing_flow_fx: 'Нет исторического курса для внешнего потока.',
    unvalued_settlement: 'Не оценены незавершённые расчёты по операции.',
    payout_breakdown_unconfirmed: 'По части выплат подтверждено только зачисление, не разбивка на валовую сумму и налог.',
    bond_principal_allocation_unapproved: 'Правило распределения базы облигации при погашении не утверждено.',
    bond_pnl_policy_unapproved: 'Правило итогового P&L облигации не утверждено.',
    bond_principal_credit_pending: 'Денежный возврат номинала ещё не зачислен на дату расчёта.',
    bond_principal_effect_pending: 'Денежный возврат номинала поступил без соответствующего факта амортизации или погашения.',
    bond_principal_cash_or_fx_unavailable: 'Не подтверждены деньги возврата номинала или курс валюты.',
    coupon_aci_allocation_unattributed: 'Нельзя однозначно отнести купон к облигации с неучтённым уплаченным НКД.',
    opening_basis_unconfirmed: 'Себестоимость начального остатка не подтверждена.',
    trade_cash_or_fx_unavailable: 'Не подтверждены деньги сделки или курс.',
    trade_order_unconfirmed: 'Порядок разнонаправленных сделок в один день не установлен.',
    position_basis_unconfirmed: 'База позиции не установлена.',
    position_conflict: 'Обнаружено противоречие в остатке бумаг.',
    bond_nominal_mismatch: 'Номинал в котировке не совпал с состоянием выпуска в журнале.',
    undated_monetary_fact: 'Дата денежного факта не доказана.',
    monetary_conflict: 'Есть спорные денежные компоненты.',
    no_root: 'У уравнения XIRR нет корня.',
    ambiguous_roots: 'У уравнения XIRR несколько корней.',
    root_count_unconfirmed: 'Единственность корня XIRR не доказана.',
    indeterminate_all_zero: 'Все сгруппированные потоки равны нулю: ставка не определена.',
    numeric_unconfirmed: 'Точность численного решения не подтверждена.',
    outside_search_window: 'Корень находится вне проверенного численного диапазона.',
    mcftr_coverage_unproven: 'Не подтверждены допустимый ряд MCFTR, торговый календарь и публикация закрытий на общем периоде.',
    boundary_not_trading: 'Начальная или конечная дата периода не была торговым днём MCFTR.',
    missing_expected_close: 'В выбранном периоде отсутствует ожидаемое закрытие MCFTR за торговый день.',
    nonpositive_benchmark_opening: 'Сравнение с MCFTR требует положительной оценки счёта на начало периода.',
    benchmark_funding: 'Модельный счёт MCFTR не допускает непокрытый вывод средств (отрицательный остаток).',
    benchmark_identity_mismatch: 'Серия индекса не совпадает с рублёвым индексом MCFTR.',
    unknown_benchmark_calendar: 'Не подтверждено время отсечки торговой сессии MCFTR.',
    not_held_at_cutoff: 'На отсечку бумаг не было.',
    settled_cutoff_unconfirmed: 'Право по поставленному остатку на отсечку не доказано.',
    source_lacks_intraday_cutoff: 'Источники (T-Invest / Smart-Lab) не передают время отсечки реестра внутри дня; право владения не утверждается.',
    dividend_source_unavailable: 'Источник дивидендных объявлений недоступен; сопоставление отсечек не подтверждено.',
  }
  if (reason == null) return ''
  if (reason.startsWith('portfolio:')) return `По портфелю: ${ledgerReason(reason.slice('portfolio:'.length))}`
  if (reason.startsWith('benchmark:')) return `По модельному счёту MCFTR: ${ledgerReason(reason.slice('benchmark:'.length))}`
  return reasons[reason] ?? 'Недостаточно подтверждённых данных.'
}

export function ledgerPercent(rate: string | null): string {
  if (rate == null) return 'Недоступно'
  const n = Number(rate)
  if (!Number.isFinite(n)) return 'Недоступно'
  if (n !== 0 && Math.abs(n) < 0.000001) return `${n < 0 ? '−' : ''}<0,0001%`
  return new Intl.NumberFormat('ru-RU', { style: 'percent', maximumFractionDigits: 4 }).format(n)
}

export function ledgerPercentagePoints(delta: string | null | undefined): string {
  if (delta == null) return 'Недоступно'
  const n = Number(delta)
  if (!Number.isFinite(n)) return 'Недоступно'
  if (n === 0) return '0 п.п.'
  if (Math.abs(n) < 0.0001) return `${n < 0 ? '−' : '+'}<0,0001 п.п.`
  const formatted = new Intl.NumberFormat('ru-RU', { maximumFractionDigits: 4 }).format(Math.abs(n))
  return `${n < 0 ? '−' : '+'}${formatted} п.п.`
}
