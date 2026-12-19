import test from 'node:test'
import assert from 'node:assert/strict'
import {
  BROKER_PERIODS,
  brokerAnalyticsQuery,
  brokerAnnualRate,
  brokerChartPoints,
  brokerClassLabel,
  brokerComparisonPoints,
  brokerMoney,
  brokerPercent,
  brokerPercentagePoints,
  brokerPeriodLabel,
  brokerPositionSecurityPath,
  brokerReasonLabel,
  brokerResultStatus,
  brokerShortReason,
  brokerYieldSummary,
} from '../src/api/brokerAnalytics.ts'

test('all four periods are offered and query keeps the selected one', () => {
  assert.deepEqual(BROKER_PERIODS, ['MONTH', 'QUARTER', 'YEAR', 'ALL'])
  assert.deepEqual(BROKER_PERIODS.map(brokerPeriodLabel), ['Месяц', 'Квартал', 'Год', 'Всё время'])
  assert.equal(brokerAnalyticsQuery('QUARTER'), 'period=QUARTER')
  assert.equal(brokerAnalyticsQuery('ALL'), 'period=ALL')
})

test('money keeps exact digits and shows a dash for an unconfirmed amount', () => {
  assert.equal(brokerMoney(null), '—')
  assert.equal(brokerMoney('0'), '0 ₽')
  assert.equal(brokerMoney('1234567.891'), '1 234 567,891 ₽')
  assert.equal(brokerPercent(null), '—')
  assert.equal(brokerPercent('-12.5'), '-12,5%')
})

test('benchmark difference always carries an explicit sign', () => {
  assert.equal(brokerPercentagePoints('3.25'), '+3,25 п.п.')
  assert.equal(brokerPercentagePoints('-3.25'), '-3,25 п.п.')
  assert.equal(brokerPercentagePoints('81.0258934610043515218853376051308'), '+81,03 п.п.')
  assert.equal(brokerPercentagePoints('-0.004'), '+0,00 п.п.')
  assert.equal(brokerPercentagePoints(null), '—')
})

test('annual XIRR rate is shown in percent, not as a raw fraction', () => {
  assert.equal(brokerAnnualRate('0.1'), '10,00%')
  assert.equal(brokerAnnualRate('-0.0525'), '-5,25%')
  assert.equal(brokerAnnualRate(null), '—')
  assert.equal(brokerAnnualRate('not-a-number'), '—')
})

test('chart keeps a gap instead of drawing it as zero', () => {
  const points = brokerChartPoints([
    { date: '2026-01-05', value: '1000.50', reason: null },
    { date: '2026-01-06', value: null, reason: 'missing_close' },
    { date: '2026-01-07', value: '0', reason: null },
  ])
  assert.deepEqual(points.map(point => point.value), [1000.5, null, 0])
})

test('comparison joins the MCFTR model to the portfolio by date', () => {
  const rows = brokerComparisonPoints(
    [
      { date: '2026-01-05', value: '100', reason: null },
      { date: '2026-01-06', value: null, reason: 'missing_close' },
      { date: '2026-01-07', value: '110', reason: null },
    ],
    [{ date: '2026-01-05', value: '100' }, { date: '2026-01-07', value: '108.5' }],
  )
  assert.deepEqual(rows, [
    { date: '2026-01-05', portfolio: 100, benchmark: 100 },
    { date: '2026-01-06', portfolio: null, benchmark: null },
    { date: '2026-01-07', portfolio: 110, benchmark: 108.5 },
  ])
})

test('classes and reasons have readable labels and never leak raw codes', () => {
  assert.equal(brokerClassLabel('EQUITY'), 'Акции')
  assert.equal(brokerClassLabel('BOND'), 'Облигации')
  assert.equal(brokerClassLabel('FUND'), 'Фонды')
  assert.equal(brokerClassLabel('CASH'), 'Деньги')
  assert.equal(brokerClassLabel('UNKNOWN'), 'Неизвестный класс')
  assert.match(brokerReasonLabel('unconfirmed_start'), /не начинается с пополнения/)
  assert.match(brokerReasonLabel('missing_close'), /цены закрытия/)
  assert.match(brokerReasonLabel('root_count_unconfirmed'), /Единственность корня/)
  assert.match(brokerReasonLabel('benchmark:root_count_unconfirmed'), /^модель MCFTR: .*Единственность корня/)
  assert.match(brokerReasonLabel('portfolio:root_count_unconfirmed'), /^портфель: .*Единственность корня/)
  assert.equal(brokerReasonLabel(null), '')
})

test('confirmed share, bond, and etf tickers become security links, never FIGI, UID, or other types', () => {
  assert.equal(brokerPositionSecurityPath({ instrumentType: 'share', ticker: 'SBER', instrumentId: 'BBG004730N88' }), '/security/SBER')
  assert.equal(brokerPositionSecurityPath({ instrumentType: 'share', ticker: 'E8SBER', instrumentId: 'E8FIXTURE001' }), '/security/E8SBER')
  assert.equal(brokerPositionSecurityPath({ instrumentType: 'bond', ticker: 'E8OFZ', instrumentId: 'E8FIXTURE002' }), '/security/E8OFZ')
  assert.equal(brokerPositionSecurityPath({ instrumentType: 'bond', ticker: 'SU26238RMFS4', instrumentId: 'BBG011FJ4HS6' }), '/security/SU26238RMFS4')
  assert.equal(brokerPositionSecurityPath({ instrumentType: 'etf', ticker: 'E8FUND', instrumentId: 'E8FIXTURE003' }), '/security/E8FUND')
  assert.equal(brokerPositionSecurityPath({ instrumentType: 'currency', ticker: 'RUB', instrumentId: 'RUB000UTSTOM' }), null)
  assert.equal(brokerPositionSecurityPath({ instrumentType: 'futures', ticker: 'SiZ6', instrumentId: 'FUT1' }), null)
  assert.equal(brokerPositionSecurityPath({ instrumentType: 'share', ticker: 'BBG004730N88', instrumentId: 'other' }), null)
  assert.equal(brokerPositionSecurityPath({ instrumentType: 'bond', ticker: 'BBG011FJ4HS6', instrumentId: 'other' }), null)
  assert.equal(brokerPositionSecurityPath({ instrumentType: 'etf', ticker: '123e4567-e89b-12d3-a456-426614174000', instrumentId: 'other' }), null)
  assert.equal(brokerPositionSecurityPath({ instrumentType: 'share', ticker: 'E8FIXTURE001', instrumentId: 'E8FIXTURE001' }), null)
  assert.equal(brokerPositionSecurityPath({ instrumentType: 'share', ticker: '', instrumentId: 'E8FIXTURE001' }), null)
  assert.equal(brokerPositionSecurityPath({ instrumentType: 'share', ticker: null, instrumentId: 'E8FIXTURE001' }), null)
})

test('profit and day change stay concise and never invent an independent day reason', () => {
  const unavailable = brokerResultStatus({
    profitRub: null,
    profitPercent: null,
    method: 'Modified Dietz · ACT/365F · Europe/Moscow',
    startValueRub: null,
    endValueRub: null,
    dayChangeRub: null,
    dayChangePercent: null,
    dayBasisDate: null,
    reason: 'unconfirmed_start',
  })
  assert.equal(unavailable.profitText, 'Не рассчитано')
  assert.equal(unavailable.profitDetail, 'Начальный остаток не подтверждён')
  assert.equal(unavailable.dayText, 'Не рассчитано')
  assert.equal(unavailable.dayDetail, 'Нет подтверждённой оценки для расчёта')
  assert.equal(unavailable.methodHint, 'Modified Dietz · ACT/365F · Europe/Moscow')
  assert.equal(brokerShortReason('portfolio:missing_close'), 'Нет цены закрытия на дату')

  const valid = brokerResultStatus({
    profitRub: '1234.56',
    profitPercent: '2.5',
    method: 'Modified Dietz',
    startValueRub: '50000',
    endValueRub: '51234.56',
    dayChangeRub: '120',
    dayChangePercent: '0.23',
    dayBasisDate: '2026-12-18',
    reason: null,
  })
  assert.equal(valid.profitText, '1 234,56 ₽')
  assert.equal(valid.profitDetail, '2,5%')
  assert.equal(valid.dayText, '120 ₽')
  assert.equal(valid.dayDetail, '0,23% · база 2026-12-18')
})

test('XIRR and MCFTR deduplicate a shared unavailability reason and preserve partial results', () => {
  const shared = brokerYieldSummary(
    { status: 'unavailable', reason: 'unconfirmed_start', mode: 'period', from: '2026-11-19', through: '2026-12-19', currency: 'RUB', method: 'XIRR', annualRate: null, residual: null },
    { status: 'unavailable', reason: 'portfolio:unconfirmed_start', series: 'MCFTR', source: 'MOEX', currency: 'RUB', method: 'XIRR', from: '2026-11-19', through: '2026-12-19', suggestedFrom: null, suggestedThrough: null, indexAnnualRate: null, indexResidual: null, deltaPercentagePoints: null, points: null, portfolio: null },
    false,
  )
  assert.match(shared.sharedReason, /не начинается с пополнения/)
  assert.equal(shared.xirrNote, '')
  assert.equal(shared.benchmarkNote, '')
  assert.equal(shared.chartNote, '')

  const partial = brokerYieldSummary(
    { status: 'available', reason: null, mode: 'period', from: '2026-11-19', through: '2026-12-19', currency: 'RUB', method: 'XIRR', annualRate: '0.12', residual: '0' },
    { status: 'unavailable', reason: 'boundary_not_trading', series: 'MCFTR', source: 'MOEX', currency: 'RUB', method: 'XIRR', from: '2026-11-19', through: '2026-12-19', suggestedFrom: '2026-11-20', suggestedThrough: '2026-12-18', indexAnnualRate: null, indexResidual: null, deltaPercentagePoints: null, points: null, portfolio: null },
    false,
  )
  assert.equal(partial.sharedReason, '')
  assert.equal(partial.xirrNote, '')
  assert.match(partial.benchmarkNote, /торговыми сессиями/)
  assert.equal(partial.chartNote, 'График сравнения не построен.')
})
