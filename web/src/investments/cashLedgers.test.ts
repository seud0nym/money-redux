import type { components } from '../api/schema'
import { cashChoices, cashLedgers, startingCash } from './cashLedgers'

type Account = components['schemas']['AccountSummary']

// Synthetic data only.
const account = (uid: string, closed = false, linkedCashOf: string[] = []) =>
  ({ uid, closed, linkedCashOf }) as Account

const shown = (investment: Account, others: Account[], ownEntries = false) =>
  cashLedgers(investment, [investment, ...others], ownEntries).map(
    (l) => `${l.account.uid}${l.newEntries ? '+' : ''}`,
  )

const open = account('c-open', false, ['i'])
const shut = account('c-shut', true, ['i'])

describe('cashLedgers', () => {
  it.each([
    ['the linked cash account alone', false, [open], false, ['c-open+']],
    ['its own ledger last and closed to new entries', false, [open], true, ['c-open+', 'i']],
    ['its own ledger when nothing is linked', false, [], false, ['i+']],
    [
      'an open cash account before a closed one',
      false,
      [shut, open],
      false,
      ['c-open+', 'c-shut+'],
    ],
    ['its own ledger first when the linked one is closed', false, [shut], false, ['i+', 'c-shut+']],
    ['the linked cash account of a closed account', true, [shut], false, ['c-shut+']],
    ['a closed account’s linked cash first', true, [shut], true, ['c-shut+', 'i+']],
    ['nothing linked to another account', false, [account('c', false, ['j'])], false, ['i+']],
  ])('gives %s', (_, closed, others, ownEntries, expected) => {
    expect(shown(account('i', closed), others, ownEntries)).toEqual(expected)
  })
})

describe('the account that the cash of a transaction goes to', () => {
  const of = (uid: string, over: Partial<Account> = {}) => ({
    ...account(uid),
    kind: 'bank',
    currency: 'AUD',
    valueOnly: false,
    ...over,
  })
  const shares = of('i', { kind: 'investment' })
  const linked = of('c', { linkedCashOf: ['i'] })
  const others = [
    shares,
    of('bank'),
    of('shut', { closed: true }),
    of('usd', { currency: 'USD' }),
    of('house', { valueOnly: true }),
    of('i-2', { kind: 'investment' }),
  ]
  const uids = (all: Account[], current?: string) =>
    cashChoices(shares, all, current).map((a) => a.uid)

  it('can be an open one in the same currency, or the investment account when none is linked', () => {
    expect(uids(others)).toEqual(['i', 'bank'])
    expect(uids([...others, linked])).toEqual(['bank', 'c'])
  })

  it('is always offered where it is now', () => {
    expect(uids([...others, linked], 'i')).toEqual(['i', 'bank', 'c'])
    expect(uids(others, 'shut')).toEqual(['i', 'bank', 'shut'])
  })

  it('starts as the linked cash account, else the investment account', () => {
    expect(startingCash(shares, [...others, linked])).toBe('c')
    expect(startingCash(shares, [...others, { ...linked, closed: true }])).toBe('i')
    expect(startingCash(shares, others)).toBe('i')
    expect(startingCash(shares, [...others, { ...linked, currency: 'USD' }])).toBe('')
  })
})
