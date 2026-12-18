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
  brokerReasonLabel,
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
