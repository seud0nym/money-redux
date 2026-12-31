import { describe, expect, test } from 'vitest'
import type { EntryContext } from '../register/draft'
import type { TxnDetail } from '../register/useEntry'
import { scheduleFromTxn } from './fromTxn'

// Synthetic data only.
const accounts = [
  { uid: 'a-1', name: 'Canary Cheque', kind: 'bank', currency: 'USD', closed: false },
  { uid: 'a-2', name: 'Canary Loan', kind: 'loan', currency: 'USD', closed: false },
  { uid: 'a-3', name: 'Canary Euro', kind: 'bank', currency: 'EUR', closed: false },
] as Parameters<typeof scheduleFromTxn>[1]

const ctxFor = (accountUid: string): EntryContext => ({
  accountUid,
  currency: accounts.find((a) => a.uid === accountUid)?.currency ?? '',
  locale: 'en-US',
  minorUnits: () => 2,
  currencyOf: () => undefined,
  transferLabel: (uid) => `to ${uid}`,
  pathSeparator: ' : ',
})

function from(over: Record<string, unknown>) {
  return scheduleFromTxn(
    {
      accountUid: 'a-1',
      postedOn: '2030-03-05',
      amountCents: -1000,
      splits: [{ amountCents: -1000 }],
      ...over,
    } as TxnDetail,
    accounts,
    ctxFor,
  )
}

describe('scheduleFromTxn', () => {
  test.each([
    ['2030-03-05', '2030-04-05', ''],
    ['2030-12-31', '2031-01-31', ''],
    ['2030-01-31', '2030-02-28', '31'],
    ['2032-01-30', '2032-02-29', '30'],
  ])('a month after %s is %s', (postedOn, startOn, monthDay) => {
    expect(from({ postedOn })).toMatchObject({ startOn, monthDay, frequency: 'monthly' })
  })

  test('money in is a deposit', () => {
    const s = from({ amountCents: 1000, splits: [{ amountCents: 1000 }] })
    expect(s).toMatchObject({ type: 'deposit', amount: '10.00' })
  })

  test('split lines keep their signs, memos and targets', () => {
    const s = from({
      splits: [
        { amountCents: -1500, categoryUid: 'c-1', categoryPath: ['A', 'B'], memo: 'one' },
        { amountCents: 500, transferAccountUid: 'a-2' },
      ],
    })
    expect(s.type).toBe('bill')
    expect(s.lines.map((l) => [l.amount, l.targetText, l.memo])).toEqual([
      ['15.00', 'A : B', 'one'],
      ['-5.00', 'to a-2', ''],
    ])
  })

  test('a transfer out goes from this account to the other', () => {
    const s = from({ splits: [{ amountCents: -1000, transferAccountUid: 'a-2' }] })
    expect(s).toMatchObject({ type: 'transfer', accountUid: 'a-1', amount: '10.00' })
    expect(s.lines[0].target).toMatchObject({ kind: 'transfer', accountUid: 'a-2' })
  })

  test('a transfer in goes from the other account to this one', () => {
    const s = from({
      accountUid: 'a-2',
      amountCents: 1000,
      splits: [{ amountCents: 1000, transferAccountUid: 'a-1' }],
    })
    expect(s).toMatchObject({ type: 'transfer', accountUid: 'a-1', amount: '10.00' })
    expect(s.lines[0]).toMatchObject({ amount: '10.00' })
    expect(s.lines[0].target).toMatchObject({ kind: 'transfer', accountUid: 'a-2' })
  })

  test('a transfer that a schedule cannot post is left to choose', () => {
    const s = from({ splits: [{ amountCents: -1000, transferAccountUid: 'a-3' }] })
    expect(s.type).toBe('bill')
    expect(s.lines[0].target).toEqual({ kind: 'none' })
  })
})
