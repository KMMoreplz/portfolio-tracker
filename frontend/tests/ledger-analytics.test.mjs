import assert from 'node:assert/strict'
import { test } from 'node:test'

async function analytics() {
  try { return await import('../src/api/ledgerAnalytics.ts') }
  catch (error) {
    if (error.code === 'ERR_MODULE_NOT_FOUND') assert.fail('Exact journal analytics presentation is absent')
    throw error
  }
}

test('money keeps all digits and distinguishes exact zero from unavailable', async () => {
  const { ledgerDecimal } = await analytics()
  assert.equal(ledgerDecimal('99999999999999999999.123456789'), '99 999 999 999 999 999 999,123456789')
  assert.equal(ledgerDecimal('0'), '0')
  assert.equal(ledgerDecimal(null), 'Недоступно')
})

test('chart retains a gap without interpreting null as zero', async () => {
  const { ledgerChartPoints } = await analytics()
  assert.deepEqual(ledgerChartPoints([
    { date: '2026-02-01', value: '0', reason: null },
    { date: '2026-02-02', value: null, reason: 'missing_fx' },
  ]).map(({ chartValue }) => chartValue), [0, null])
})

test('percentage points preserve sign, precision and unavailable state', async () => {
  const { ledgerPercentagePoints } = await analytics()
  assert.equal(ledgerPercentagePoints('10'), '+10 п.п.')
  assert.equal(ledgerPercentagePoints('-6.65955'), '−6,6596 п.п.')
  assert.equal(ledgerPercentagePoints('0'), '0 п.п.')
  assert.equal(ledgerPercentagePoints('0.00001'), '+<0,0001 п.п.')
  assert.equal(ledgerPercentagePoints(null), 'Недоступно')
})

test('comparison chart aligns portfolio and benchmark points without turning gaps into zeroes', async () => {
  const { ledgerComparisonChartPoints } = await analytics()
  const rows = ledgerComparisonChartPoints(
    [
      { date: '2026-02-01', value: '100', reason: null },
      { date: '2026-02-02', value: null, reason: 'missing_close' },
      { date: '2026-02-03', value: '115.25', reason: null },
    ],
    [
      { date: '2026-02-01', value: '100' },
      { date: '2026-02-02', value: '101.5' },
    ],
  )
  assert.deepEqual(
    rows.map(({ chartValue, benchmarkChartValue, value, benchmarkValue }) => ({
      chartValue,
      benchmarkChartValue,
      value,
      benchmarkValue,
    })),
    [
      { chartValue: 100, benchmarkChartValue: 100, value: '100', benchmarkValue: '100' },
      { chartValue: null, benchmarkChartValue: 101.5, value: null, benchmarkValue: '101.5' },
      { chartValue: 115.25, benchmarkChartValue: null, value: '115.25', benchmarkValue: null },
    ],
  )
})

test('bond and coupon attribution reasons map to readable messages', async () => {
  const { ledgerReason, ledgerAnalyticsQuery, payoutMatchLabel } = await analytics()
  assert.match(ledgerReason('bond_principal_credit_pending'), /номинал/i)
  assert.match(ledgerReason('coupon_aci_allocation_unattributed'), /НКД/i)
  assert.match(ledgerReason('source_lacks_intraday_cutoff'), /отсечки/i)
  assert.match(ledgerReason('dividend_source_unavailable'), /недоступен/i)
  assert.match(payoutMatchLabel('matched'), /без повторного учёта/i)
  assert.match(payoutMatchLabel('credited'), /Уже зачислено/i)
  assert.match(payoutMatchLabel('ambiguous_match'), /Неоднозначн/i)
  assert.equal(ledgerAnalyticsQuery('2026-02-01', '2026-02-04'), 'from=2026-02-01&through=2026-02-04')
  assert.equal(ledgerAnalyticsQuery('2026-02-01', '2026-02-04', { forceRefresh: true }),
    'from=2026-02-01&through=2026-02-04&forceRefresh=true')
})
