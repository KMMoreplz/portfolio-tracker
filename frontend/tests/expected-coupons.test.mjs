import test from 'node:test'
import assert from 'node:assert/strict'
import {
  couponIssueLabel,
  couponIssueReasonText,
  couponMoneyText,
  couponQuantityText,
  currentMoscowMonth,
  expectedCouponsEmptyMessage,
  expectedCouponsPath,
} from '../src/api/expectedCoupons.ts'

test('formats exact expected coupon money and shows Неизвестно for missing values', () => {
  assert.equal(couponMoneyText('42.50', 'RUB'), '42,50 RUB')
  assert.equal(couponMoneyText('425.00', 'RUB'), '425,00 RUB')
  assert.equal(couponMoneyText('12.345', 'CNY'), '12,345 CNY')
  assert.equal(couponMoneyText(null, 'RUB'), 'Неизвестно')
  assert.equal(couponMoneyText('', 'RUB'), 'Неизвестно')
  assert.equal(couponMoneyText('42.50', null), '42,50 (валюта неизвестна)')
  assert.equal(couponQuantityText('10'), '10')
  assert.equal(couponQuantityText('1.25'), '1,25')
  assert.equal(couponQuantityText(null), 'Неизвестно')
})

test('uses Moscow calendar month boundary and encodes account/month path', () => {
  assert.equal(currentMoscowMonth(new Date('2026-06-30T20:59:59Z')), '2026-06')
  assert.equal(currentMoscowMonth(new Date('2026-06-30T21:00:00Z')), '2026-07')
  assert.equal(
    expectedCouponsPath('11111111-1111-1111-1111-111111111111', '2026-07'),
    '/broker-connections/11111111-1111-1111-1111-111111111111/expected-coupons?month=2026-07',
  )
})

test('distinguishes past month, empty month, no bonds, partial data, and provider/snapshot failure', () => {
  const base = {
    month: '2026-12', zone: 'Europe/Moscow', asOfDate: '2026-12-19',
    snapshotAt: '2026-12-19T10:00:00Z', source: 'moex-iss', coupons: [], issues: [],
  }
  assert.match(expectedCouponsEmptyMessage({ ...base, status: 'past_month', reason: null }), /прошедший месяц/i)
  assert.match(expectedCouponsEmptyMessage({ ...base, status: 'no_bonds', reason: null }), /нет облигаций/i)
  assert.match(expectedCouponsEmptyMessage({ ...base, status: 'available', reason: null }), /ожидаемых купонов.*нет/i)
  assert.match(expectedCouponsEmptyMessage({ ...base, status: 'partial', reason: 'partial_coverage' }), /неполны/i)
  assert.match(expectedCouponsEmptyMessage({ ...base, status: 'unavailable', reason: 'snapshot_unavailable' }), /снимок/i)
  assert.match(expectedCouponsEmptyMessage({ ...base, status: 'unavailable', reason: 'schedule_unavailable' }), /поставщик/i)
  assert.match(expectedCouponsEmptyMessage({ ...base, status: 'unavailable', reason: 'broker_connection_unavailable' }), /интеграция/i)
  assert.match(couponIssueReasonText('unknown_amount'), /не определена/i)
  assert.match(couponIssueReasonText('deadline_exceeded'), /время ожидания/i)
  assert.match(couponIssueReasonText('lookup_limit_exceeded'), /предел числа запросов/i)
  assert.equal(couponIssueLabel({ isin: 'RU000A1038V6', ticker: 'E8OFZ', instrumentName: 'ОФЗ E8', instrumentId: 'FIGI1', reason: 'bond_not_covered' }), 'ОФЗ E8')
  assert.equal(couponIssueLabel({ isin: 'RU000A1038V6', ticker: null, instrumentName: null, instrumentId: 'FIGI1', reason: 'bond_not_covered' }), 'RU000A1038V6')
})
