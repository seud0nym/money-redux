import type { components } from '../api/schema'
import { cashLedgers } from './cashLedgers'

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
