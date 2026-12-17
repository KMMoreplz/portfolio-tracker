import test from 'node:test';
import assert from 'node:assert/strict';
import { decimalText, moneyText, sumDecimals } from '../src/api/decimal.ts';

test('decimal presentation and calendar totals preserve precision and separate currencies', () => {
  assert.equal(sumDecimals(['10.25', '20.50', '-1.33']), '29.42');
  assert.equal(sumDecimals(['9007199254740993.000000009', '0.000000001']), '9007199254740993.00000001');
  assert.equal(sumDecimals(['1.20', '2.340']), '3.54');
  assert.equal(decimalText('1234567.8900'), '1 234 567,8900');
  assert.equal(moneyText('10.25', 'RUB'), '10,25 RUB');
  assert.equal(moneyText(null, 'RUB'), '—');
});
