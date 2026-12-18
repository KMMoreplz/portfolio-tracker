import test from 'node:test'
import assert from 'node:assert/strict'
import {
  assetClassLabel,
  excludedFromSharesText,
  formatPp,
  formatRub,
  previousTradingDateCandidate,
  rebalanceActionLabel,
  rebalanceQuery,
  rebalanceReasonLabel,
  rebalanceStatusLabel,
  rebalanceTargetPercentValid,
  SHARE_BASE_CAPTION,
  shiftIsoDate,
} from '../src/api/rebalance.ts'

test('rebalanceTargetPercentValid validates integer pair summing to 100', () => {
  assert.equal(rebalanceTargetPercentValid(60, 40), true)
  assert.equal(rebalanceTargetPercentValid(100, 0), true)
  assert.equal(rebalanceTargetPercentValid(0, 100), true)
  assert.equal(rebalanceTargetPercentValid(60, 30), false)
  assert.equal(rebalanceTargetPercentValid(-5, 105), false)
  assert.equal(rebalanceTargetPercentValid(60.5, 39.5), false)
})

test('rebalanceQuery normalizes optional parameters cleanly', () => {
  const q1 = rebalanceQuery({
    mode: 'CONTRIBUTION',
    asOf: '2026-02-10',
    budgetRub: ' 15000,50 ',
    ticker: ' sber ',
    isin: ' ru0009029540 ',
  })
  assert.equal(q1, 'mode=CONTRIBUTION&asOf=2026-02-10&budgetRub=15000.50&ticker=SBER&isin=RU0009029540')

  const q2 = rebalanceQuery({
    mode: 'TRANSFER',
    asOf: '2026-02-10',
    budgetRub: '   ',
    ticker: '',
  })
  assert.equal(q2, 'mode=TRANSFER&asOf=2026-02-10')
})

test('previousTradingDateCandidate skips Saturday and Sunday', () => {
  // 2026-02-09 is Monday -> previous weekday is Friday 2026-02-06.
  assert.equal(previousTradingDateCandidate('2026-02-09'), '2026-02-06')
  // 2026-02-08 is Sunday -> Friday 2026-02-06.
  assert.equal(previousTradingDateCandidate('2026-02-08'), '2026-02-06')
  assert.equal(shiftIsoDate('2026-02-10', -1), '2026-02-09')
})

test('labels and formatters present explicit honest statuses without synthetic fallbacks', () => {
  assert.equal(rebalanceStatusLabel('blocked'), 'Расчёт заблокирован')
  assert.equal(rebalanceStatusLabel('partial_alignment'), 'Частичное выравнивание без продаж')
  assert.match(rebalanceReasonLabel('current_snapshot_only'), /текущему составу/i)
  assert.match(rebalanceReasonLabel('broker_valuation_unavailable'), /нулём/i)
  assert.match(rebalanceReasonLabel('broker_currency_unconfirmed'), /валютные позиции.*рублёвые/i)
  assert.match(rebalanceReasonLabel('no_securities'), /свободные денежные средства/i)
  assert.match(rebalanceReasonLabel('instrument_metadata_unavailable'), /lotSize = 1/)
  assert.equal(assetClassLabel('EQUITY'), 'Акции')
  assert.equal(assetClassLabel('BOND'), 'Облигации')
  assert.equal(assetClassLabel('UNKNOWN'), 'Неизвестный класс')
  assert.equal(rebalanceActionLabel('BUY'), 'Купить')
  assert.equal(rebalanceActionLabel('SELL'), 'Продать')
  assert.equal(formatRub(null), 'Недоступно')
  assert.equal(formatPp(2.5), '+2.50 п.п.')
  assert.equal(formatPp(-3.25), '-3.25 п.п.')
})

test('funds stay out of the share base and the caption says so', () => {
  assert.match(SHARE_BASE_CAPTION, /только акции и облигации/i)
  assert.match(SHARE_BASE_CAPTION, /не увеличивает доступный бюджет/i)
  assert.equal(excludedFromSharesText(null), '')
  assert.equal(excludedFromSharesText(undefined), '')
  assert.match(excludedFromSharesText(20000), /Исключено из долей: .*20.?000,00/)
  assert.match(rebalanceReasonLabel('no_equity_or_bond'), /Нет акций и облигаций для распределения/)
  assert.doesNotMatch(rebalanceReasonLabel('unknown_asset_class'), /ETF/)
})
