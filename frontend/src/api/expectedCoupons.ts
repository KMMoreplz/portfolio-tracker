import { decimalText } from './decimal.ts'

export type ExpectedCouponItem = {
  couponDate: string
  isin: string
  ticker: string | null
  instrumentName: string | null
  amountPerBond: string | null
  currency: string | null
  quantity: string | null
  estimatedAmount: string | null
  reason: string | null
}

export type ExpectedCouponIssue = {
  isin: string | null
  ticker: string | null
  instrumentName: string | null
  instrumentId: string | null
  reason: string
}

export type ExpectedCoupons = {
  month: string
  zone: string
  asOfDate: string
  status: 'available' | 'partial' | 'no_bonds' | 'past_month' | 'unavailable'
  reason: string | null
  snapshotAt: string | null
  source: string
  coupons: ExpectedCouponItem[]
  issues: ExpectedCouponIssue[]
}

const issueReasons: Record<string, string> = {
  snapshot_partial: 'Снимок счёта неполный: часть позиций не подтверждена.',
  isin_unavailable: 'Не удалось подтвердить ISIN выпуска по данным брокера.',
  bond_not_covered: 'Выпуск не найден в расписании MOEX ISS.',
  moex_unavailable: 'Поставщик расписания MOEX ISS временно недоступен.',
  market_data_unavailable: 'Сервис рыночных данных временно недоступен.',
  invalid_response: 'Получен некорректный ответ от поставщика расписания.',
  schedule_incomplete: 'Расписание купонов получено не полностью.',
  identity_mismatch: 'Поставщик вернул строки другого выпуска; они отброшены.',
  invalid_row: 'Часть строк расписания имеет некорректный формат.',
  invalid_amount: 'Сумма купона в ответе поставщика некорректна.',
  unknown_amount: 'Сумма купона пока не определена поставщиком.',
  unknown_currency: 'Валюта купона не определена.',
  unknown_quantity: 'Текущее количество бумаг не подтверждено.',
  conflicting_coupon_data: 'Поставщик вернул противоречащие значения на одну дату.',
  short_position_unsupported: 'Отрицательная позиция не поддерживается для оценки купона.',
  deadline_exceeded: 'Превышено время ожидания расписания; данные по выпуску не проверены.',
  lookup_limit_exceeded: 'Достигнут предел числа запросов за одно открытие; данные по выпуску не проверены.',
}

export function currentMoscowMonth(now: Date = new Date()): string {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Europe/Moscow',
    year: 'numeric',
    month: '2-digit',
  }).formatToParts(now)
  const year = parts.find(part => part.type === 'year')?.value
  const month = parts.find(part => part.type === 'month')?.value
  return `${year}-${month}`
}

export function expectedCouponsPath(account: string, month: string): string {
  const params = month ? `?month=${encodeURIComponent(month)}` : ''
  return `/broker-connections/${encodeURIComponent(account)}/expected-coupons${params}`
}

export function couponMoneyText(value: string | null | undefined, currency: string | null | undefined): string {
  if (value == null || value === '') return 'Неизвестно'
  const formatted = decimalText(value)
  return currency ? `${formatted} ${currency}` : `${formatted} (валюта неизвестна)`
}

export function couponQuantityText(value: string | null | undefined): string {
  if (value == null || value === '') return 'Неизвестно'
  return decimalText(value)
}

export function couponIssueReasonText(reason: string): string {
  return issueReasons[reason] || 'Часть данных о купонах недоступна.'
}

export function couponIssueLabel(issue: ExpectedCouponIssue): string {
  return issue.instrumentName || issue.ticker || issue.isin || issue.instrumentId || 'Выпуск не указан'
}

export function expectedCouponsEmptyMessage(data: ExpectedCoupons): string {
  if (data.status === 'past_month') {
    return 'Выбран прошедший месяц: будущие купоны для него не показываются. Полученные выплаты отражены выше.'
  }
  if (data.status === 'no_bonds') {
    return 'В текущем снимке счёта нет облигаций.'
  }
  if (data.status === 'unavailable') {
    if (data.reason === 'snapshot_unavailable') {
      return 'Не удалось получить подтверждённый снимок позиций брокера. Ожидаемые купоны недоступны.'
    }
    if (data.reason === 'broker_connection_unavailable') {
      return 'Интеграция с Т-Инвестициями недоступна.'
    }
    return 'Поставщик расписания купонов недоступен.'
  }
  if (data.status === 'partial' || data.issues.length > 0) {
    return 'Подтверждённых ожидаемых купонов на этот месяц не найдено, но данные по части выпусков неполны.'
  }
  return 'В выбранном месяце ожидаемых купонов по текущим облигациям нет.'
}
