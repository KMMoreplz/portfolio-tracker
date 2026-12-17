export function decimalText(value: string | null | undefined): string {
  if (value == null || value === '') return '—';
  const match = value.match(/^(-?)(\d+)(?:\.(\d+))?$/);
  if (!match) return value;
  const grouped = match[2].replace(/\B(?=(\d{3})+(?!\d))/g, ' ');
  return `${match[1]}${grouped}${match[3] !== undefined ? `,${match[3]}` : ''}`;
}

export function moneyText(value: string | null | undefined, currency: string | null | undefined): string {
  return value == null ? '—' : `${decimalText(value)} ${currency || ''}`.trim();
}

export function sumDecimals(values: Array<string | null | undefined>): string {
  const parsed = values.filter((value): value is string => value != null && value !== '').map(value => {
    const match = value.match(/^(-?)(\d+)(?:\.(\d+))?$/);
    if (!match) throw new Error('Invalid decimal');
    return { negative: match[1] === '-', units: match[2], fraction: match[3] || '' };
  });
  const scale = Math.max(0, ...parsed.map(value => value.fraction.length));
  let total = 0n;
  for (const value of parsed) {
    const digits = `${value.units}${value.fraction.padEnd(scale, '0')}`;
    total += BigInt(digits) * (value.negative ? -1n : 1n);
  }
  const negative = total < 0n;
  const digits = (negative ? -total : total).toString().padStart(scale + 1, '0');
  const units = scale ? digits.slice(0, -scale) : digits;
  const fraction = scale ? digits.slice(-scale).replace(/0+$/, '') : '';
  return `${negative ? '-' : ''}${units}${fraction ? `.${fraction}` : ''}`;
}

const moscowDateTime = new Intl.DateTimeFormat('ru-RU', {
  timeZone: 'Europe/Moscow', day: '2-digit', month: '2-digit', year: 'numeric', hour: '2-digit', minute: '2-digit', second: '2-digit',
});
const moscowDate = new Intl.DateTimeFormat('ru-RU', { timeZone: 'Europe/Moscow', day: '2-digit', month: '2-digit', year: 'numeric' });

export function moscowDateTimeText(value: string | null | undefined): string {
  if (!value) return '—';
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? 'Дата не указана' : moscowDateTime.format(date);
}

export function moscowDateText(value: string | null | undefined): string {
  if (!value) return '—';
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? 'Дата не указана' : moscowDate.format(date);
}
