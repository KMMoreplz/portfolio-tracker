import test from 'node:test'
import assert from 'node:assert/strict'
import { brokerHistoryPagination, splitCalendarTaxTotals } from '../src/api/brokerConnections.ts'

test('history pagination uses filtered total and never renders 1 of 0', () => {
  assert.deepEqual(brokerHistoryPagination(0, 100, 0), {
    currentPage: 0,
    totalPages: 0,
    label: 'Страниц: 0 (нет записей)',
    hasPrev: false,
    hasNext: false,
  })
  assert.deepEqual(brokerHistoryPagination(0, 100, 42), {
    currentPage: 1,
    totalPages: 1,
    label: 'Страница 1 из 1',
    hasPrev: false,
    hasNext: false,
  })
  assert.deepEqual(brokerHistoryPagination(0, 100, 205), {
    currentPage: 1,
    totalPages: 3,
    label: 'Страница 1 из 3',
    hasPrev: false,
    hasNext: true,
  })
  assert.deepEqual(brokerHistoryPagination(100, 100, 205), {
    currentPage: 2,
    totalPages: 3,
    label: 'Страница 2 из 3',
    hasPrev: true,
    hasNext: true,
  })
  assert.deepEqual(brokerHistoryPagination(200, 100, 205), {
    currentPage: 3,
    totalPages: 3,
    label: 'Страница 3 из 3',
    hasPrev: true,
    hasNext: false,
  })
})

test('calendar tax totals separate payments, monthly tax, and all-history tax by currency', () => {
  const split = splitCalendarTaxTotals({
    totals: [
      { type: 'OPERATION_TYPE_DIVIDEND', currency: 'RUB', amount: '100' },
      { type: 'OPERATION_TYPE_COUPON', currency: 'RUB', amount: '50' },
      { type: 'OPERATION_TYPE_DIVIDEND_TAX', currency: 'RUB', amount: '-13' },
    ],
    allHistoryTaxTotals: [
      { type: 'OPERATION_TYPE_DIVIDEND_TAX', currency: 'RUB', amount: '-42.6' },
      { type: 'OPERATION_TYPE_DIVIDEND_TAX', currency: 'USD', amount: '-2.25' },
      { type: 'OPERATION_TYPE_DIVIDEND', currency: 'RUB', amount: '999' },
    ],
  })
  assert.equal(split.paymentTotals.length, 2)
  assert.deepEqual(split.monthlyTaxTotals, [
    { type: 'OPERATION_TYPE_DIVIDEND_TAX', currency: 'RUB', amount: '-13' },
  ])
  assert.deepEqual(split.allHistoryTaxTotals, [
    { type: 'OPERATION_TYPE_DIVIDEND_TAX', currency: 'RUB', amount: '-42.6' },
    { type: 'OPERATION_TYPE_DIVIDEND_TAX', currency: 'USD', amount: '-2.25' },
  ])

  const empty = splitCalendarTaxTotals({ totals: [] })
  assert.deepEqual(empty.paymentTotals, [])
  assert.deepEqual(empty.monthlyTaxTotals, [])
  assert.deepEqual(empty.allHistoryTaxTotals, [])
})
