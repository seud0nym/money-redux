import { TEST_MINOR_UNITS } from '../test/currencies'
import {
  draftFromTxn,
  emptyDraft,
  emptyLine,
  followCurrency,
  kindOfAmount,
  pickTarget,
  REGISTER_KINDS,
  toSave,
} from './draft'
import type { RegisterContext } from './draft'
import type { TxnDetail } from './useEntry'

const UUID7 = /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/

const ctx: RegisterContext = {
  kind: 'bank',
  accountName: (u) => u,
  accountUid: 'a-canary',
  currency: 'USD',
  locale: 'en-US',
  minorUnits: TEST_MINOR_UNITS,
  currencyOf: () => 'USD',
  transferLabel: (u) => u,
  pathSeparator: ':',
}

function filled(currency = 'USD') {
  const d = emptyDraft('2024-02-29', currency)
  d.amount = '-5.00'
  return d
}

describe('draft uid for an idempotent create', () => {
  it('emptyDraft sets a fresh UUIDv7 newUid each time', () => {
    const a = emptyDraft('2024-02-29', 'USD')
    const b = emptyDraft('2024-02-29', 'USD')
    expect(a.newUid).toMatch(UUID7)
    expect(b.newUid).toMatch(UUID7)
    expect(a.newUid).not.toBe(b.newUid)
  })

  it('toSave sends the draft newUid as input.uid for a new transaction', () => {
    const d = filled()
    const save = toSave(d, ctx)
    expect(save.uid).toBeUndefined()
    expect(save.input.uid).toBe(d.newUid)
  })

  it('toSave twice from the same draft sends the same uid', () => {
    const d = filled()
    expect(toSave(d, ctx).input.uid).toBe(toSave(d, ctx).input.uid)
  })

  it('toSave sends uid null when editing', () => {
    const d = { ...filled(), uid: 't-canary', version: 7 }
    const save = toSave(d, ctx)
    expect(save.uid).toBe('t-canary')
    expect(save.input.uid).toBeNull()
  })
})

// Issue 210: an amount is read and shown at the book's scale for the currency, not Intl's.
describe("amounts at the book's minor units", () => {
  // Intl reports 0 digits for AFN; the book (ISO 4217) has 2.
  const afn: RegisterContext = { ...ctx, currency: 'AFN', currencyOf: () => 'AFN' }

  it('reads a typed AFN amount in hundredths', () => {
    const d = filled('AFN')
    d.amount = '-1.50'
    expect(toSave(d, afn).input.amountCents).toBe(-150)
  })

  it('shows a stored AFN amount with its two decimals for editing', () => {
    const t = {
      uid: 't-canary',
      version: 1,
      postedOn: '2024-02-29',
      amountCents: -150,
      clearedState: 'uncleared',
      voided: false,
      splits: [{ uid: 's-canary', amountCents: -150 }],
    } as TxnDetail
    const d = draftFromTxn(t, afn)
    expect(d.amount).toBe('1.50')
    expect(d.lines[0].amount).toBe('1.50')
    expect(toSave(d, afn).input.amountCents).toBe(-150)
  })

  it('refuses an amount in a currency the book does not have', () => {
    expect(() => toSave(filled('XTS'), ctx)).toThrow()
  })
})

// Issue 335: an amount is sent with the currency it was typed in, never with a later one.
describe('the currency of an entry', () => {
  // Another window has changed the account's currency since.
  const now: RegisterContext = { ...ctx, currency: 'NZD', currencyOf: () => 'AUD' }

  it('is kept once an amount is typed, and sent with it', () => {
    const d = filled()
    expect(followCurrency(d, now)).toBe(d)
    expect(toSave(d, now).input).toMatchObject({ amountCents: -500, currencyCode: 'USD' })
  })

  it("follows the account's while no amount is typed", () => {
    const d = followCurrency(emptyDraft('2024-02-29', 'USD'), now)
    expect(d.currency).toBe('NZD')
    expect(followCurrency(d, now)).toBe(d)
  })

  it('is kept for the amount on the other side of a transfer', () => {
    const d = filled()
    d.lines[0].target = { kind: 'transfer', accountUid: 'a-2', label: 'x' }
    d.lines[0].otherAmount = '4.00'
    d.lines[0].otherCurrency = 'EUR'
    expect(followCurrency(d, now)).toBe(d)
    expect(toSave(d, now).input.splits[0]).toMatchObject({
      transferAmountCents: 400,
      transferCurrencyCode: 'EUR',
    })
    d.lines[0].otherAmount = ''
    expect(followCurrency(d, now).lines[0].otherCurrency).toBe('AUD')
  })

  it("starts over in the account's once the total is cleared, dropping the lines' amounts", () => {
    const d = filled()
    d.lines = [
      { ...emptyLine(), memo: 'x', amount: '-3.00' },
      { ...emptyLine(), amount: '-2.00' },
    ]
    expect(followCurrency(d, now)).toBe(d)
    const cleared = followCurrency({ ...d, amount: '' }, now)
    expect(cleared.currency).toBe('NZD')
    expect(cleared.lines.map((l) => [l.memo, l.amount])).toEqual([
      ['x', ''],
      ['', ''],
    ])
    // With the currency unchanged, clearing the total leaves the lines alone.
    const same = { ...d, amount: '' }
    expect(followCurrency(same, ctx)).toBe(same)
  })

  it('drops a transfer that is not possible in the new currency', () => {
    const line = {
      ...emptyLine(),
      target: { kind: 'transfer', accountUid: 'a-2', label: 'x' } as const,
      targetText: 'x',
    }
    const d = { ...filled(), amount: '', lines: [line] }
    const only = (currency: string) => ({
      ...now,
      canTransfer: (_: string, c: string) => c === currency,
    })
    expect(followCurrency(d, only('NZD')).lines[0].target).toEqual(line.target)
    expect(followCurrency(d, only('USD')).lines[0]).toMatchObject({
      target: { kind: 'none' },
      targetText: '',
    })
  })

  it('drops the amount on the other side when the account picked is in another currency', () => {
    const target = { kind: 'transfer', accountUid: 'a-2', label: 'x' } as const
    const typed = { ...emptyLine(), otherAmount: '4.00', otherCurrency: 'AUD' }
    expect(pickTarget(typed, target, now)).toMatchObject({ otherAmount: '4.00' })
    expect(pickTarget({ ...typed, otherCurrency: 'EUR' }, target, now)).toMatchObject({
      otherAmount: '',
      otherCurrency: 'AUD',
    })
  })
})

describe('kindOfAmount', () => {
  it('reads a register amount by its sign, and no amount as an expense', () => {
    expect(kindOfAmount('5.00', ctx, REGISTER_KINDS)).toBe('income')
    expect(kindOfAmount('-5.00', ctx, REGISTER_KINDS)).toBe('expense')
    expect(kindOfAmount('', ctx, REGISTER_KINDS)).toBe('expense')
    expect(kindOfAmount('Canary', ctx, REGISTER_KINDS)).toBe('expense')
  })

  it("reads a bill's amount in the direction of its type", () => {
    const out = { positive: 'expense', blank: 'expense' } as const
    expect(kindOfAmount('5.00', ctx, out)).toBe('expense')
    expect(kindOfAmount('-5.00', ctx, out)).toBe('income')
    expect(kindOfAmount('', ctx, out)).toBe('expense')
  })
})
