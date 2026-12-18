export type RebalanceMode = 'CONTRIBUTION' | 'TRANSFER'

export type RebalanceAssetClass = 'EQUITY' | 'BOND' | 'UNKNOWN'

export type RebalanceStatus =
  | 'blocked'
  | 'within_threshold'
  | 'no_action'
  | 'partial_alignment'
  | 'action_required'

export interface RebalanceTargetView {
  accountId: string
  configured: boolean
  equityPercent: number | null
  bondPercent: number | null
  deviationThresholdPp: number
  minAmountRub: number
  updatedAt: string | null
}

export interface UpdateRebalanceTargetRequest {
  equityPercent: number
  bondPercent: number
  deviationThresholdPp: number | null
  minAmountRub: number | null
}

export interface ClassBreakdown {
  assetClass: RebalanceAssetClass
  valueRub: number | null
  currentSharePercent: number | null
  targetSharePercent: number | null
  deviationPp: number | null
  projectedValueRub: number | null
  projectedSharePercent: number | null
}

export interface ClassRecommendation {
  assetClass: RebalanceAssetClass
  action: 'BUY' | 'SELL' | 'HOLD'
  amountRub: number
}

export interface HoldingItem {
  instrumentName?: string | null
  instrumentId: number | null
  sourceInstrumentId: string | null
  ticker: string
  isin: string | null
  assetClass: RebalanceAssetClass
  quantity: number
  tradingCurrency: string | null
  valueRub: number | null
}

export interface InstrumentLotEstimate {
  confirmed: boolean
  reason: string | null
  ticker: string
  isin: string | null
  assetClass: RebalanceAssetClass | null
  action: 'BUY' | 'SELL' | 'HOLD' | null
  currency: string | null
  lotSize: number | null
  unitPriceInCurrency: number | null
  unitPriceRub: number | null
  lotCostRub: number | null
  lots: number | null
  quantity: number | null
  estimatedAmountRub: number | null
  unallocatedRub: number | null
  heldQuantity: number | null
  cappedByHolding: boolean
}

export interface RebalanceEvaluation {
  accountId: string
  accountMode: 'MANUAL' | 'BROKER' | string
  asOf: string
  currency: string
  mode: RebalanceMode
  status: RebalanceStatus
  reason: string | null
  target: RebalanceTargetView
  equityValueRub: number | null
  bondValueRub: number | null
  fundsValueRub?: number | null
  shareBaseRub?: number | null
  securitiesValueRub: number | null
  freeCashRub: number | null
  totalAccountValueRub: number | null
  effectiveBudgetRub: number | null
  budgetFromFreeCash: boolean
  actionNeeded: boolean
  withinThreshold: boolean
  partialAlignment: boolean
  requiredExtraBudgetRub: number | null
  classes: ClassBreakdown[]
  recommendations: ClassRecommendation[]
  holdings: HoldingItem[]
  instrumentEstimate: InstrumentLotEstimate | null
  warnings: string[]
  snapshotAt: string | null
}

/** Подпись рядом с долями: фонды и деньги исключены только из базы долей и рекомендаций. */
export const SHARE_BASE_CAPTION =
  'Ребалансировка учитывает только акции и облигации. Фонды и деньги не входят в доли. Стоимость фондов не увеличивает доступный бюджет.'

export function excludedFromSharesText(fundsValueRub: number | null | undefined): string {
  return fundsValueRub == null ? '' : `Исключено из долей: ${formatRub(fundsValueRub)}`
}

export function moscowTodayIso(now = new Date()): string {
  return new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Europe/Moscow',
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  }).format(now)
}

export function shiftIsoDate(day: string, days: number): string {
  const d = new Date(`${day}T00:00:00Z`)
  d.setUTCDate(d.getUTCDate() + days)
  return d.toISOString().slice(0, 10)
}

export function previousTradingDateCandidate(day: string): string {
  const d = new Date(`${day}T00:00:00Z`)
  do {
    d.setUTCDate(d.getUTCDate() - 1)
  } while (d.getUTCDay() === 0 || d.getUTCDay() === 6)
  return d.toISOString().slice(0, 10)
}

export function rebalanceQuery(params: {
  mode: RebalanceMode
  asOf?: string
  budgetRub?: string
  ticker?: string
  isin?: string
}): string {
  const search = new URLSearchParams({ mode: params.mode })
  if (params.asOf) search.set('asOf', params.asOf)
  const budget = params.budgetRub?.trim()
  if (budget) search.set('budgetRub', budget.replace(',', '.'))
  const ticker = params.ticker?.trim().toUpperCase()
  if (ticker) search.set('ticker', ticker)
  const isin = params.isin?.trim().toUpperCase()
  if (isin) search.set('isin', isin)
  return search.toString()
}

export function rebalanceTargetPercentValid(equity: number, bond: number): boolean {
  return Number.isInteger(equity)
    && Number.isInteger(bond)
    && equity >= 0
    && equity <= 100
    && bond >= 0
    && bond <= 100
    && equity + bond === 100
}

export function rebalanceStatusLabel(status: RebalanceStatus): string {
  switch (status) {
    case 'blocked':
      return 'Расчёт заблокирован'
    case 'within_threshold':
      return 'Отклонение в пределах порога'
    case 'no_action':
      return 'Операция не требуется'
    case 'partial_alignment':
      return 'Частичное выравнивание без продаж'
    case 'action_required':
      return 'Рекомендуется ребалансировка'
  }
}

export function rebalanceReasonLabel(reason: string | null): string {
  if (!reason) return ''
  const map: Record<string, string> = {
    current_snapshot_only: 'Для брокерского счёта доступен только расчёт по текущему составу; прошлая дата не восстанавливается из снимка.',
    broker_snapshot_unavailable: 'Текущий состав брокера недоступен или доступ отозван. Журнал и календарь остаются доступными.',
    broker_snapshot_incomplete: 'Брокер не подтвердил полный текущий снимок; показаны только известные суммы и позиции.',
    broker_currency_unconfirmed: 'Не удалось подтвердить, что все валютные позиции в снимке — рублёвые. Известные оценки бумаг показаны, но рекомендации недоступны.',
    broker_valuation_unavailable: 'Для части позиций брокер не вернул рублёвую оценку. Нулём она не заменяется.',
    broker_quantity_unavailable: 'Для части позиций брокер не вернул подтверждённое количество.',
    broker_cash_unavailable: 'Брокер не подтвердил свободный рублёвый остаток для долива. Укажите бюджет вручную или выберите перенос.',
    incomplete_history: 'История счёта неполна или содержит неподтверждённые факты.',
    position_conflict: 'Обнаружено расхождение количества в журнале позиций.',
    before_opening: 'Дата оценки предшествует начальному остатку позиции.',
    unvalued_settlement: 'Есть незавершённые расчёты без подтверждённой даты.',
    empty_portfolio: 'На выбранную дату на счёте нет ценных бумаг и свободных средств.',
    no_securities: 'На счёте есть только свободные денежные средства без открытых позиций; доли классов не определены.',
    unknown_asset_class: 'В составе есть инструмент неподтверждённого типа (не акция, не облигация и не фонд); доли и рекомендации не рассчитаны.',
    no_equity_or_bond: 'Нет акций и облигаций для распределения: фонды и деньги не входят в доли правила.',
    target_not_configured: 'Сначала сохраните целевое правило ребалансировки (сумма долей акций и облигаций 100%).',
    missing_close: 'Нет подтверждённой цены закрытия на выбранную дату (возможно, торговый день ещё не закрыт или был выходным).',
    market_data_unavailable: 'Сервис рыночных данных недоступен; оценка не может быть подтверждена.',
    missing_fx: 'Отсутствует официальный курс ЦБ РФ на выбранную дату для валюты актива или денежного остатка.',
    bond_nominal_mismatch: 'Номинал или параметры облигации в журнале не совпадают с рыночными данными выпуска.',
    within_threshold: 'Отклонение не превышает заданный порог (п.п.).',
    empty_budget: 'Отклонение превышает порог, но бюджет пополнения и свободный остаток равны 0 ₽; продажи в режиме долива запрещены.',
    below_min_amount: 'Расчётная сумма операции ниже минимального порога в рублях.',
    instrument_metadata_unavailable: 'Не удалось подтвердить лотность и метаданные бумаги; синтетический lotSize = 1 не подставляется.',
    no_action_for_class: 'Для класса выбранной бумаги не требуется сделка по текущему расчёту.',
    position_not_held: 'Выбранная бумага не найдена среди открытых позиций счёта; продажа невозможна.',
    asset_class_mismatch: 'Класс выбранной бумаги не совпадает с классом рекомендации.',
  }
  return map[reason] ?? reason
}

export function assetClassLabel(assetClass: RebalanceAssetClass | null): string {
  switch (assetClass) {
    case 'EQUITY':
      return 'Акции'
    case 'BOND':
      return 'Облигации'
    case 'UNKNOWN':
      return 'Неизвестный класс'
    default:
      return 'Не определён'
  }
}

export function rebalanceActionLabel(action: 'BUY' | 'SELL' | 'HOLD' | null): string {
  switch (action) {
    case 'BUY':
      return 'Купить'
    case 'SELL':
      return 'Продать'
    case 'HOLD':
      return 'Без операции'
    default:
      return 'Нет данных'
  }
}

export function formatRub(value: number | null | undefined): string {
  if (value == null || !Number.isFinite(value)) return 'Недоступно'
  return `${new Intl.NumberFormat('ru-RU', {
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  }).format(value)} ₽`
}

export function formatPercent(value: number | null | undefined): string {
  if (value == null || !Number.isFinite(value)) return '—'
  return `${value.toFixed(2)}%`
}

export function formatPp(value: number | null | undefined): string {
  if (value == null || !Number.isFinite(value)) return '—'
  const sign = value > 0 ? '+' : ''
  return `${sign}${value.toFixed(2)} п.п.`
}
