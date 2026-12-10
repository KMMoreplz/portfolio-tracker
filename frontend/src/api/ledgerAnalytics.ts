export type LedgerAccount = { accountId: string; mode: 'MANUAL' | 'BROKER' }
export type LedgerPosition = { instrumentId: number; ticker: string; quantity: string; costBasis: string | null;
  nominal: string | null; nominalCurrency: string | null; cleanTradeBasis: string | null }
export type NativeMoney = Record<string, string>
export type LedgerSummary = {
  status: string; reasons: string[]; currency: string; asOf: string; firstFactDay: string | null;
  costBasis: string | null; realizedPnl: string | null; unrealizedPnl: string | null; valuationReason: string | null;
  positions: LedgerPosition[]; cash: NativeMoney; fees: NativeMoney; taxes: NativeMoney; payoutCredits: NativeMoney;
  grossPayouts: NativeMoney; netPayouts: NativeMoney; accruedInterest: NativeMoney; principalCredits: NativeMoney;
}
export type LedgerHistoryPoint = { date: string; value: string | null; reason: string | null }
export type LedgerHistory = { currency: string; zone: string; points: LedgerHistoryPoint[] }
export type LedgerXirr = { status: string; reason: string | null; mode: string; from: string; through: string;
  currency: string; method: string; annualRate: string | null }
export type LedgerBenchmark = { status: string; reason: string | null; series: string; source: string;
  from: string; through: string; portfolio: LedgerXirr }
export type LedgerCalendar = { status: string; announcementsAvailable: boolean;
  facts: { operationId: string; cashType: string; cashDate: string; currency: string; amount: string }[];
  announcements: { kind: string; ticker: string; declaredDate: string; lastBuyDate: string | null; recordDate: string | null;
    paymentDate: string | null; amountPerShare: string | null; currency: string | null; source: string;
    entitlementQuantity: string | null; entitlementReason: string | null }[];
  forecast: { ticker: string; from: string; through: string; currency: string; estimate: string; assumptions: string }[];
}

export function ledgerDecimal(value: string | null, currency?: string | null): string {
  if (value == null) return 'Недоступно'
  const [whole, fraction] = value.split('.')
  const amount = whole.replace(/\B(?=(\d{3})+(?!\d))/g, ' ') + (fraction ? ',' + fraction : '')
  return currency ? `${amount} ${currency}` : amount
}

export function ledgerChartPoints(points: LedgerHistoryPoint[]) {
  return points.map(point => {
    const n = point.value == null ? null : Number(point.value)
    return { ...point, chartValue: n != null && Number.isFinite(n) ? n : null }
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
    not_held_at_cutoff: 'На отсечку бумаг не было.',
    settled_cutoff_unconfirmed: 'Право по поставленному остатку на отсечку не доказано.',
  }
  return reason == null ? '' : reasons[reason] ?? 'Недостаточно подтверждённых данных.'
}

export function ledgerPercent(rate: string | null): string {
  if (rate == null) return 'Недоступно'
  const n = Number(rate)
  if (!Number.isFinite(n)) return 'Недоступно'
  if (n !== 0 && Math.abs(n) < 0.000001) return `${n < 0 ? '−' : ''}<0,0001%`
  return new Intl.NumberFormat('ru-RU', { style: 'percent', maximumFractionDigits: 4 }).format(n)
}
