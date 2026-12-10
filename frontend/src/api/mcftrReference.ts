export interface McftrReference {
  available: boolean
  close: string | null
  changePercent: string | null
  date: string | null
  source: string
}

function decimal(value: string): string {
  if (!/^\d+(?:\.\d+)?$/.test(value)) throw new Error('Некорректное значение индекса')
  const [whole, fraction = ''] = value.split('.')
  return `${whole.replace(/\B(?=(\d{3})+(?!\d))/g, ' ')},${fraction.padEnd(2, '0')}`
}

export function mcftrClose(value: string): string { return `${decimal(value)} п.` }
export function mcftrChange(value: string | null): string {
  if (value === null) return 'Изменение недоступно'
  if (!/^-?\d+\.\d{2}$/.test(value)) throw new Error('Некорректное изменение индекса')
  const negative = value.startsWith('-')
  const magnitude = negative ? value.slice(1) : value
  const sign = negative ? '−' : /^0\.00$/.test(value) ? '' : '+'
  return `${sign}${decimal(magnitude)}% к предыдущему закрытию`
}
export function mcftrDate(date: string): string {
  const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(date)
  if (!match) throw new Error('Некорректная дата индекса')
  return `${match[3]}.${match[2]}.${match[1]}`
}
