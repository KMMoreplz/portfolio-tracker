import { decimalText } from './decimal.ts'

export type BrokerPeriod = 'MONTH' | 'QUARTER' | 'YEAR' | 'ALL'

export type BrokerHolding = {
  ticker: string | null
  name: string | null
  assetClass: string
  quantity: string | null
  unitPriceRub: string | null
  valueRub: string | null
  reason: string | null
}

export type BrokerCurrent = {
  status: string
  reason: string | null
  snapshotAt: string | null
  totalRub: string | null
  securitiesRub: string | null
  sharesRub: string | null
  bondsRub: string | null
  fundsRub: string | null
  freeCashRub: string | null
  partial: boolean
  holdings: BrokerHolding[]
}

export type BrokerFlows = {
  depositsRub: string | null
  depositsCount: number
  withdrawalsRub: string | null
  withdrawalsCount: number
  netInvestedRub: string | null
  investedBeforeRub: string | null
  investedInPeriodRub: string | null
}

export type BrokerPayouts = { dividendsRub: string | null; dividendsCount: number; couponsRub: string | null; couponsCount: number }
export type BrokerExpenses = { taxesRub: string | null; taxesCount: number; commissionsRub: string | null; commissionsCount: number }

export type BrokerResult = {
  profitRub: string | null
  profitPercent: string | null
  method: string
  startValueRub: string | null
  endValueRub: string | null
  dayChangeRub: string | null
  dayChangePercent: string | null
  dayBasisDate: string | null
  reason: string | null
}

export type BrokerPoint = { date: string; value: string | null; reason: string | null }

export type BrokerStructureItem = { ticker: string; name: string | null; assetClass: string; valueRub: string | null; sharePercent: string | null }
export type BrokerClassItem = { assetClass: string; valueRub: string | null; sharePercent: string | null; reason: string | null }
export type BrokerMonthlyPayout = { month: string; dividendsRub: string | null; couponsRub: string | null }

export type BrokerXirr = {
  status: string
  reason: string | null
  mode: string
  from: string
  through: string
  currency: string
  method: string
  annualRate: string | null
  residual: string | null
}

export type BrokerBenchmarkPoint = { date: string; value: string }

export type BrokerBenchmark = {
  status: string
  reason: string | null
  series: string
  source: string
  currency: string
  method: string
  from: string
  through: string
  suggestedFrom: string | null
  suggestedThrough: string | null
  indexAnnualRate: string | null
  indexResidual: string | null
  deltaPercentagePoints: string | null
  points: BrokerBenchmarkPoint[] | null
  portfolio: BrokerXirr | null
}

export type BrokerSnapshotPosition = {
  instrumentId: string | null
  ticker: string | null
  instrumentType: string | null
  quantity: string | null
  unitPriceRub: string | null
  accruedInterestRub: string | null
  valueRub: string | null
  instrumentName: string | null
}

export type BrokerSnapshot = {
  receivedAt: string
  positions: BrokerSnapshotPosition[]
  sharesRub: string | null
  bondsRub: string | null
  fundsRub: string | null
  totalRub: string | null
  cashRub: string | null
  cashReceivedAt: string | null
  partial: boolean
}

export type BrokerAnalytics = {
  status: string
  reasons: string[]
  currency: string
  zone: string
  period: string
  from: string
  to: string
  priceConvention: string
  synchronizedAt: string | null
  current: BrokerCurrent
  flows: BrokerFlows
  payouts: BrokerPayouts
  expenses: BrokerExpenses
  result: BrokerResult
  valueSeries: BrokerPoint[]
  investedSeries: BrokerPoint[]
  profitSeries: BrokerPoint[]
  structure: BrokerStructureItem[]
  classes: BrokerClassItem[]
  structureBaseRub: string | null
  classesBaseRub: string | null
  monthlyPayouts: BrokerMonthlyPayout[]
  xirr: BrokerXirr
  benchmark: BrokerBenchmark
  portfolio: BrokerSnapshot | null
}

export const BROKER_PERIODS: BrokerPeriod[] = ['MONTH', 'QUARTER', 'YEAR', 'ALL']

export function brokerAnalyticsQuery(period: BrokerPeriod): string {
  return new URLSearchParams({ period }).toString()
}

export function brokerPeriodLabel(period: BrokerPeriod): string {
  switch (period) {
    case 'MONTH': return 'Месяц'
    case 'QUARTER': return 'Квартал'
    case 'YEAR': return 'Год'
    case 'ALL': return 'Всё время'
  }
}

export function brokerMoney(value: string | null | undefined): string {
  return value == null || value === '' ? '—' : `${decimalText(value)} ₽`
}

export function brokerPercent(value: string | null | undefined): string {
  return value == null || value === '' ? '—' : `${decimalText(value)}%`
}

export function brokerPercentagePoints(value: string | null | undefined): string {
  if (value == null || value === '') return '—'
  const rate = Number(value)
  if (!Number.isFinite(rate)) return '—'
  // Разница ставок показывается до 0,01 п.п.: полная десятичная дробь остаётся в DTO и тестах.
  const rounded = rate.toFixed(2)
  const normalized = Number(rounded) === 0 ? '0.00' : rounded
  return `${Number(normalized) < 0 ? '' : '+'}${decimalText(normalized)} п.п.`
}

export function brokerAnnualRate(value: string | null | undefined): string {
  if (value == null || value === '') return '—'
  const rate = Number(value)
  return Number.isFinite(rate) ? `${decimalText((rate * 100).toFixed(2))}%` : '—'
}

export function brokerReasonLabel(reason: string | null | undefined): string {
  if (!reason) return ''
  const map: Record<string, string> = {
    no_history: 'Сохранённой истории выбранного источника пока нет.',
    unconfirmed_start: 'История не начинается с пополнения пустого счёта: начальный остаток не подтверждён, исторические оценки не рассчитаны.',
    before_history_start: 'Дата раньше первой сохранённой операции.',
    missing_close: 'Нет подтверждённой цены закрытия выпуска на дату.',
    market_data_unavailable: 'Сервис рыночных данных недоступен для выпуска.',
    instrument_metadata_unavailable: 'Не удалось подтвердить выпуск по тикеру источника.',
    instrument_identity_mismatch: 'Идентификатор выпуска в источнике не совпадает с рыночными данными.',
    instrument_unresolved: 'Выпуск не сопоставлен с рыночными данными.',
    missing_fx: 'Нет подтверждённого курса валюты на дату.',
    position_conflict: 'Воспроизведённое количество уходит в минус: истории не хватает для оценки.',
    unconfirmed_start_value: 'Начальная оценка периода не подтверждена.',
    unconfirmed_end: 'Текущая оценка не подтверждена.',
    nonpositive_base: 'База доходности неположительна: процент не выводится, прибыль в рублях показана.',
    no_previous_valuation: 'Нет предыдущей сопоставимой оценки для изменения за день.',
    undated_operation: 'Часть операций источника без даты: они не проведены в расчёт.',
    flow_sign_mismatch: 'Знак внешнего потока противоречит типу операции; использована абсолютная сумма.',
    broker_snapshot_unavailable: 'Текущий состав брокера недоступен.',
    broker_valuation_unavailable: 'Для части позиций брокер не вернул рублёвую оценку.',
    broker_total_unavailable: 'Официальный итог счёта не подтверждён.',
    source_unavailable: 'Источник не выбран или доступ отозван.',
    broker_connection_unavailable: 'Подключение брокера недоступно.',
    mcftr_coverage_unproven: 'Покрытие MCFTR на интервале не подтверждено.',
    boundary_not_trading: 'Границы интервала не являются торговыми сессиями.',
    missing_expected_close: 'В интервале нет обязательного закрытия MCFTR.',
    invalid_period: 'Интервал сравнения непригоден.',
    nonpositive_benchmark_opening: 'Открытие модельного счёта неположительно.',
    root_count_unconfirmed: 'Единственность корня XIRR не подтверждена: возможны несколько решений.',
    ambiguous_roots: 'У XIRR несколько корней: единственная ставка не подтверждена.',
    indeterminate_all_zero: 'Все потоки нулевые: ставка XIRR не определена.',
    no_root: 'У XIRR нет корня на допустимом интервале.',
    numeric_unconfirmed: 'Численное решение XIRR не подтверждено.',
    outside_search_window: 'Ставка XIRR вне диапазона поиска.',
    benchmark_funding: 'Модельный счёт MCFTR нельзя пополнить на дату потока.',
    benchmark_identity_mismatch: 'Данные MCFTR не совпадают с выбранным индексом.',
    incomplete_history: 'История MCFTR неполна на интервале.',
    missing_flow_fx: 'Нет курса валюты для потока в модельном счёте MCFTR.',
    unknown_benchmark_calendar: 'Торговый календарь MCFTR не подтверждён.',
    unknown_start: 'Начальная дата модельного счёта MCFTR не подтверждена.',
  }
  const separator = reason.indexOf(':')
  if (separator > 0) {
    const prefix = reason.slice(0, separator)
    const base = brokerReasonLabel(reason.slice(separator + 1))
    if (prefix === 'benchmark') return `модель MCFTR: ${base}`
    if (prefix === 'portfolio') return `портфель: ${base}`
  }
  return map[reason] ?? reason
}

/** Координаты для графика: JS Number допустим только здесь, транспорт остаётся строковым. */
export function brokerChartPoints(points: BrokerPoint[]): Array<{ date: string; value: number | null }> {
  return points.map(point => ({
    date: point.date,
    value: point.value == null || point.value === '' ? null : Number(point.value),
  }))
}

export function brokerComparisonPoints(portfolio: BrokerPoint[], benchmark: BrokerBenchmarkPoint[] | null) {
  const index = new Map((benchmark ?? []).map(point => [point.date, Number(point.value)]))
  return portfolio.map(point => ({
    date: point.date,
    portfolio: point.value == null || point.value === '' ? null : Number(point.value),
    benchmark: index.has(point.date) ? index.get(point.date) ?? null : null,
  }))
}

export function brokerClassLabel(assetClass: string): string {
  switch (assetClass) {
    case 'EQUITY': return 'Акции'
    case 'BOND': return 'Облигации'
    case 'FUND': return 'Фонды'
    case 'CASH': return 'Деньги'
    default: return 'Неизвестный класс'
  }
}

const LINKABLE_INSTRUMENT_TYPES = new Set(['share', 'bond', 'etf'])
const VALID_SECURITY_TICKER = /^[A-Z0-9][A-Z0-9._-]{0,31}$/i
const FIGI_PATTERN = /^BBG[0-9A-Z]{9}$/i
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

/** Ссылка на страницу бумаги разрешена для акций, облигаций и фондов с подтверждённым тикером (не FIGI/UID). */
export function brokerPositionSecurityPath(position: {
  instrumentType: string | null
  ticker: string | null
  instrumentId: string | null
}): string | null {
  if (!position.instrumentType || !LINKABLE_INSTRUMENT_TYPES.has(position.instrumentType)) return null
  const ticker = position.ticker?.trim()
  if (!ticker || !VALID_SECURITY_TICKER.test(ticker)) return null
  if (position.instrumentId && ticker.toUpperCase() === position.instrumentId.trim().toUpperCase()) return null
  if (FIGI_PATTERN.test(ticker) || UUID_PATTERN.test(ticker)) return null
  return `/security/${encodeURIComponent(ticker)}`
}

export function brokerShortReason(reason: string | null | undefined): string {
  if (!reason) return ''
  const shortMap: Record<string, string> = {
    no_history: 'Нет сохранённой истории',
    unconfirmed_start: 'Начальный остаток не подтверждён',
    before_history_start: 'Дата раньше начала истории',
    missing_close: 'Нет цены закрытия на дату',
    market_data_unavailable: 'Рыночные данные недоступны',
    instrument_metadata_unavailable: 'Выпуск не подтверждён',
    instrument_identity_mismatch: 'Конфликт идентификатора выпуска',
    instrument_unresolved: 'Выпуск не сопоставлен',
    missing_fx: 'Нет курса валюты на дату',
    position_conflict: 'Недостаточно истории позиций',
    unconfirmed_start_value: 'Начальная оценка не подтверждена',
    unconfirmed_end: 'Текущая оценка не подтверждена',
    nonpositive_base: 'База доходности неположительна',
    no_previous_valuation: 'Нет предыдущей оценки',
    source_unavailable: 'Источник недоступен',
    broker_connection_unavailable: 'Подключение недоступно',
    broker_snapshot_unavailable: 'Снимок брокера недоступен',
  }
  const normalized = reason.startsWith('portfolio:') ? reason.slice('portfolio:'.length) : reason
  return shortMap[normalized] ?? brokerReasonLabel(reason)
}

export function brokerResultStatus(result: BrokerResult) {
  const profitAvailable = result.profitRub != null && result.profitRub !== ''
  const dayAvailable = result.dayChangeRub != null && result.dayChangeRub !== ''
  const profitReason = result.reason ? brokerShortReason(result.reason) : 'Нет подтверждённой оценки для расчёта'
  return {
    profitAvailable,
    profitText: profitAvailable ? brokerMoney(result.profitRub) : 'Не рассчитано',
    profitDetail: profitAvailable
      ? [
          result.profitPercent != null && result.profitPercent !== '' ? brokerPercent(result.profitPercent) : null,
          (result.profitPercent == null || result.profitPercent === '') && result.reason ? brokerShortReason(result.reason) : null,
        ].filter(Boolean).join(' · ')
      : profitReason,
    dayAvailable,
    dayText: dayAvailable ? brokerMoney(result.dayChangeRub) : 'Не рассчитано',
    // When backend shares one reason across profit and day change, keep the day-change note neutral.
    dayDetail: dayAvailable
      ? [
          result.dayChangePercent != null && result.dayChangePercent !== '' ? brokerPercent(result.dayChangePercent) : null,
          result.dayBasisDate ? `база ${result.dayBasisDate}` : null,
        ].filter(Boolean).join(' · ')
      : (result.dayBasisDate ? `база ${result.dayBasisDate}` : 'Нет подтверждённой оценки для расчёта'),
    methodHint: result.method,
  }
}

function normalizedReasonCode(reason: string | null | undefined): string | null {
  if (!reason) return null
  return reason.startsWith('portfolio:') ? reason.slice('portfolio:'.length) : reason
}

export function brokerYieldSummary(xirr: BrokerXirr, benchmark: BrokerBenchmark, hasComparison: boolean) {
  const xirrMissing = xirr.annualRate == null || xirr.annualRate === ''
  const benchmarkMissing = benchmark.indexAnnualRate == null || benchmark.indexAnnualRate === ''
  const xirrCode = normalizedReasonCode(xirr.reason)
  const benchmarkCode = normalizedReasonCode(benchmark.reason)

  if (xirrMissing && benchmarkMissing && !hasComparison && xirrCode && benchmarkCode && xirrCode === benchmarkCode) {
    return {
      sharedReason: brokerReasonLabel(xirrCode),
      xirrNote: '',
      benchmarkNote: '',
      chartNote: '',
    }
  }

  return {
    sharedReason: '',
    xirrNote: xirr.reason ? brokerReasonLabel(xirr.reason) : '',
    benchmarkNote: benchmark.reason ? brokerReasonLabel(benchmark.reason) : '',
    chartNote: !hasComparison ? (benchmark.reason ? 'График сравнения не построен.' : 'Недостаточно данных для графика сравнения.') : '',
  }
}
