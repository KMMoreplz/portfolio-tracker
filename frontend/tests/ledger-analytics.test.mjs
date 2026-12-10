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
