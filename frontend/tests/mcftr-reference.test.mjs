import assert from 'node:assert/strict'
import { test } from 'node:test'

test('index values are strings with date-only Moscow display and signed change', async () => {
  let format
  try { format = await import('../src/api/mcftrReference.ts') }
  catch (error) {
    if (error.code === 'ERR_MODULE_NOT_FOUND') assert.fail('MCFTR presentation is absent')
    throw error
  }
  assert.equal(format.mcftrClose('6463.1'), '6 463,10 п.')
  assert.equal(format.mcftrChange('-0.26'), '−0,26% к предыдущему закрытию')
  assert.equal(format.mcftrChange('10.00'), '+10,00% к предыдущему закрытию')
  assert.equal(format.mcftrChange(null), 'Изменение недоступно')
  assert.equal(format.mcftrDate('2026-12-08'), '08.12.2026')
})
