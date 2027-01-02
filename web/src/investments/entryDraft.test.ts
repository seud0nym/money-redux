import { ApiError } from '../api/errors'
import {
  draftFromDetail,
  emptyInvestmentDraft,
  followAccount,
  isInvestmentChanged,
  settle,
  toInvestmentSave,
} from './entryDraft'
import type { InvestmentDraft, InvestmentTxnDetail } from './entryDraft'

// Synthetic data only, with canary strings.
const ctx = { minorUnits: (c: string) => (c === 'JPY' ? 0 : 2), locale: 'en-US' }
const trust = { uid: 's-1', name: 'Canary Trust', currency: 'AUD' }

function draft(over: Partial<InvestmentDraft> = {}): InvestmentDraft {
  return {
    ...emptyInvestmentDraft('2026-12-28', 'AUD', 'c-1'),
    security: trust,
    securityText: trust.name,
    ...over,
  }
}

const detail = (over: Partial<InvestmentTxnDetail> = {}): InvestmentTxnDetail => ({
  uid: 't-1',
  accountUid: 'i-1',
  postedOn: '2026-12-02',
  activity: 'buy',
  securityUid: 's-1',
  securityName: 'Canary Trust',
  symbol: 'CNRY',
  quantityE8: '3500000000',
  priceE10: '3500000000000',
  priceCurrencyCode: 'AUD',
  commissionCents: 1250,
  accruedInterestCents: null,
  totalCents: 1_226_250,
  currencyCode: 'AUD',
  cash: { accountUid: 'c-1', accountName: 'Canary Cash', txnUid: 'x-1' },
  memo: 'CANARY_MEMO',
  clearedState: 'cleared',
  voided: true,
  imported: true,
  version: 4,
  ...over,
})

const figures = ({ quantity, price, commission, total, workedOut }: InvestmentDraft) => [
  quantity,
  price,
  commission,
  total,
  workedOut,
]

/** The code and field an unfinished draft is refused with. */
function refusal(d: InvestmentDraft) {
  try {
    toInvestmentSave(d, ctx)
  } catch (err) {
    if (err instanceof ApiError) return [err.code, err.params.field]
    throw err
  }
  return undefined
}

describe('working out the figure left empty', () => {
  it.each([
    ['the total of a buy', { quantity: '35', price: '350', commission: '12.50' }, '12262.50'],
    [
      'the total of a sale',
      { activity: 'sell', quantity: '160', price: '625', commission: '500' },
      '99500.00',
    ],
    ['the total without a commission', { quantity: '1.5', price: '2.25' }, '3.38'],
  ])('gives %s', (_, over, total) => {
    const d = settle(draft(over), 'price', ctx)
    expect(d.total).toBe(total)
    expect(d.workedOut).toBe('total')
  })

  it('gives the price, to all its decimals', () => {
    const d = settle(draft({ quantity: '3', total: '105', commission: '5' }), 'total', ctx)
    expect(d.price).toBe('33.3333333333')
    expect(d.workedOut).toBe('price')
  })

  it('gives the quantity', () => {
    const sale = { activity: 'sell', price: '2', commission: '10', total: '90' }
    expect(settle(draft(sale), 'total', ctx).quantity).toBe('50')
  })

  it('works in the minor units of the currency', () => {
    const yen = { ...trust, currency: 'JPY' }
    const d = draft({ currency: 'JPY', security: yen, quantity: '3', price: '33.5' })
    expect(settle(d, 'price', ctx).total).toBe('101')
  })

  it.each([
    [{ quantity: '10' }],
    [{ quantity: 'x', price: '5' }],
    [{ quantity: '0', total: '5' }],
    [{ quantity: '2', total: '5', commission: '10' }],
    [{ quantity: '-2', price: '5' }],
    [{ quantity: '90000000', price: '900000', commission: '90000000000000' }],
  ])('leaves it empty when the others give none: %j', (over) => {
    const d = draft(over)
    expect(figures(settle(d, 'quantity', ctx))).toEqual(figures(d))
  })

  it('leaves it empty when the price is in another currency than the total', () => {
    const d = draft({ security: { ...trust, currency: 'USD' }, quantity: '10', price: '5' })
    expect(settle(d, 'price', ctx).total).toBe('')
  })

  it('leaves the price of units that cost nothing empty', () => {
    const d = draft({ activity: 'add_shares', quantity: '5', total: '0' })
    expect(figures(settle(d, 'total', ctx))).toEqual(['5', '', '', '0', undefined])
  })
})

describe('changing a figure once all are there', () => {
  const full = settle(draft({ quantity: '10', price: '5' }), 'price', ctx)

  it('works the same one out again', () => {
    expect(figures(settle({ ...full, quantity: '20' }, 'quantity', ctx))).toEqual([
      '20',
      '5',
      '',
      '100.00',
      'total',
    ])
    expect(settle({ ...full, commission: '9.95' }, 'commission', ctx).total).toBe('59.95')
  })

  it('changes the price when the total worked out is corrected', () => {
    const d = settle({ ...full, total: '50.01' }, 'total', ctx)
    expect(figures(d)).toEqual(['10', '5.001', '', '50.01', 'price'])
    expect(figures(settle({ ...d, price: '6' }, 'price', ctx))).toEqual([
      '10',
      '6',
      '',
      '60.00',
      'total',
    ])
  })

  it('keeps which one it was while another cannot be read', () => {
    const d = settle(draft({ quantity: '4', total: '100' }), 'total', ctx)
    const mistyped = settle({ ...d, quantity: '5x' }, 'quantity', ctx)
    expect(mistyped.price).toBe('25.00')
    expect(figures(settle({ ...mistyped, quantity: '5' }, 'quantity', ctx))).toEqual([
      '5',
      '20.00',
      '',
      '100',
      'price',
    ])
  })

  it('follows the activity, whose commission is taken from a sale', () => {
    const d = settle({ ...full, commission: '5' }, 'commission', ctx)
    expect(d.total).toBe('55.00')
    expect(settle({ ...d, activity: 'sell' }, 'commission', ctx).total).toBe('45.00')
    // Shares added have no commission, though one was typed.
    expect(settle({ ...d, activity: 'add_shares' }, 'commission', ctx).total).toBe('50.00')
  })

  it('leaves figures that were read alone when only the security changes', () => {
    const read = draftFromDetail(detail({ totalCents: 1_226_249 }), '', ctx)
    expect(settle(read, 'security', ctx)).toEqual(read)
  })

  it('counts accrued interest in the total', () => {
    const read = draftFromDetail(
      detail({ accruedInterestCents: -1000, totalCents: 1_227_250 }),
      '',
      ctx,
    )
    expect(settle({ ...read, quantity: '36' }, 'quantity', ctx).total).toBe('12622.50')
    expect(settle({ ...read, activity: 'sell' }, 'commission', ctx).total).toBe('12247.50')
  })
})

describe('the request', () => {
  it('has the figures scaled, the price’s currency and a uid of its own', () => {
    const d = draft({
      quantity: '1,000.5',
      price: '2',
      commission: '',
      total: '2,001',
      memo: ' Canary ',
    })
    expect(toInvestmentSave(d, ctx)).toEqual({
      uid: undefined,
      version: undefined,
      input: {
        uid: d.newUid,
        postedOn: '2026-12-28',
        activity: 'buy',
        securityUid: 's-1',
        quantityE8: '100050000000',
        priceE10: '20000000000',
        priceCurrencyCode: 'AUD',
        commissionCents: null,
        totalCents: 200_100,
        currencyCode: 'AUD',
        cashAccountUid: 'c-1',
        memo: 'Canary',
        clearedState: 'uncleared',
        voided: false,
      },
    })
  })

  it('leaves out what the activity does not have, though it was typed', () => {
    const all = { quantity: '5', price: '2', commission: '1', total: '11' }
    const sent = (activity: string) => {
      const { input } = toInvestmentSave(draft({ ...all, activity }), ctx)
      return [
        input.quantityE8,
        input.priceE10,
        input.priceCurrencyCode,
        input.commissionCents,
        input.totalCents,
        input.cashAccountUid,
      ]
    }
    expect(sent('dividend')).toEqual([null, null, null, null, 1100, 'c-1'])
    expect(sent('remove_shares')).toEqual(['500000000', null, null, null, null, null])
    expect(sent('add_shares')).toEqual(['500000000', '20000000000', 'AUD', null, 1100, null])
    expect(sent('reinvest_dividend')).toEqual(['500000000', '20000000000', 'AUD', 100, 1100, null])
  })

  it('can do without a security where the activity can, and without a price for added shares', () => {
    const none = { security: undefined, securityText: '' }
    expect(refusal(draft({ ...none, activity: 'interest', total: '5' }))).toBeUndefined()
    expect(refusal(draft({ activity: 'add_shares', quantity: '5', total: '0' }))).toBeUndefined()
  })

  const all = { quantity: '5', price: '2', total: '10' }
  it.each<[Partial<InvestmentDraft>, string, string]>([
    [{ ...all, postedOn: '' }, 'DATE_REQUIRED', 'postedOn'],
    [{ ...all, securityText: '' }, 'SECURITY_REQUIRED', 'securityUid'],
    [{ ...all, securityText: 'Canary T' }, 'SECURITY_REQUIRED', 'securityUid'],
    [{ activity: 'dividend', total: '5', securityText: 'x' }, 'SECURITY_REQUIRED', 'securityUid'],
    [{ ...all, cashUid: '' }, 'TRANSFER_ACCOUNT_REQUIRED', 'cashAccountUid'],
    [{ ...all, quantity: '' }, 'FIGURE_REQUIRED', 'quantityE8'],
    [{ ...all, price: '' }, 'FIGURE_REQUIRED', 'priceE10'],
    [{ activity: 'dividend' }, 'FIGURE_REQUIRED', 'totalCents'],
    [{ activity: 'add_shares', quantity: '5' }, 'COST_REQUIRED', 'totalCents'],
    [{ ...all, quantity: '0' }, 'AMOUNT_INVALID', 'quantityE8'],
    [{ ...all, total: '10.001' }, 'AMOUNT_INVALID', 'totalCents'],
    [{ ...all, activity: 'sell', quantity: '-5' }, 'FIGURE_NEGATIVE', 'quantityE8'],
    [{ activity: 'other_expense', total: '-5' }, 'FIGURE_NEGATIVE', 'totalCents'],
  ])('is refused for %j', (over, code, field) => {
    expect(refusal(draft(over))).toEqual([code, field])
  })
})

describe('editing one that was read', () => {
  it('sends back all that it is, and leaves the cash where it is', () => {
    const d = draftFromDetail(detail(), '', ctx)
    expect(figures(d)).toEqual(['35', '350.00', '12.50', '12262.50', undefined])
    const { uid, version, input } = toInvestmentSave({ ...d, memo: 'Canary new' }, ctx)
    expect([uid, version]).toEqual(['t-1', 4])
    expect(input).toMatchObject({
      uid: null,
      quantityE8: '3500000000',
      priceE10: '3500000000000',
      commissionCents: 1250,
      totalCents: 1_226_250,
      cashAccountUid: null,
      memo: 'Canary new',
      clearedState: 'cleared',
      voided: true,
    })
  })

  it('keeps every digit of a quantity and a price past 2^53, changed or not', () => {
    const big = { quantityE8: '9223372036854775807', priceE10: '9007199254740993' }
    const d = draftFromDetail(detail(big), '', ctx)
    expect(figures(d).slice(0, 2)).toEqual(['92233720368.54775807', '900719.9254740993'])
    expect(toInvestmentSave({ ...d, memo: 'Canary new' }, ctx).input).toMatchObject(big)
    expect(toInvestmentSave({ ...d, total: '5' }, ctx).input).toMatchObject(big)
  })

  it('does not save an amount that was not read exactly, unless it is typed again', () => {
    const d = draftFromDetail(detail({ totalCents: Infinity }), '', ctx)
    const refused = { code: 'AMOUNT_INVALID', params: { field: 'totalCents' } }
    expect(() => toInvestmentSave({ ...d, memo: 'Canary new' }, ctx)).toThrow(
      expect.objectContaining(refused),
    )
    expect(() => toInvestmentSave({ ...d, commission: '1' }, ctx)).toThrow(
      expect.objectContaining(refused),
    )
    expect(toInvestmentSave({ ...d, total: '5' }, ctx).input.totalCents).toBe(500)
  })

  it('leaves the total as it is when the accrued interest was not read exactly', () => {
    const d = draftFromDetail(detail({ accruedInterestCents: -Infinity }), '', ctx)
    expect(settle({ ...d, quantity: '36' }, 'quantity', ctx).total).toBe(d.total)
  })

  it('works out a price past 2^53, but no amount', () => {
    const typed = { quantity: '1', price: '', total: '1000000.01' }
    expect(settle(draft(typed), 'total', ctx).price).toBe('1000000.01')
    const over = { quantity: '100000000', price: '1000000', total: '' }
    expect(settle(draft(over), 'price', ctx).total).toBe('')
  })

  it.each([
    [{ quantity: '92233720368.54775808', price: '1', total: '1' }, 'quantityE8'],
    [{ quantity: '1', price: '922337203.6854775808', total: '1' }, 'priceE10'],
    [{ quantity: '1', price: '1', total: '90071992547409.92' }, 'totalCents'],
  ])('refuses a figure larger than the server takes: %j', (over, field) => {
    expect(refusal(draft(over))).toEqual(['AMOUNT_INVALID', field])
  })

  it('names the account the cash moves to', () => {
    const d = { ...draftFromDetail(detail(), '', ctx), cashUid: 'c-2' }
    expect(toInvestmentSave(d, ctx).input.cashAccountUid).toBe('c-2')
  })

  it('sends figures that the activity has no field for only while none is changed', () => {
    const odd = detail({
      activity: 'remove_shares',
      priceE10: null,
      commissionCents: null,
      totalCents: 700,
      cash: null,
    })
    const d = draftFromDetail(odd, 'c-1', ctx)
    expect(toInvestmentSave(d, ctx).input.totalCents).toBe(700)
    expect(toInvestmentSave({ ...d, quantity: '3' }, ctx).input.totalCents).toBeNull()
  })

  it('keeps cash that is not in the book so, and gives cash to one that becomes a buy', () => {
    const without = draftFromDetail(detail({ cash: null }), 'c-1', ctx)
    expect(without.cashUid).toBe('')
    expect(toInvestmentSave(without, ctx).input.cashAccountUid).toBeNull()

    const added = draftFromDetail(detail({ activity: 'add_shares', cash: null }), 'c-1', ctx)
    expect(toInvestmentSave(added, ctx).input.cashAccountUid).toBeNull()
    const bought = { ...added, activity: 'buy' }
    expect(toInvestmentSave(bought, ctx).input.cashAccountUid).toBe('c-1')
  })
})

describe('the currency', () => {
  it('follows the account until an amount is typed', () => {
    expect(followAccount(draft({ quantity: '5' }), 'USD').currency).toBe('USD')
    expect(followAccount(draft({ total: '5' }), 'USD').currency).toBe('AUD')
    expect(followAccount(draft({ commission: '5' }), 'USD').currency).toBe('AUD')
  })

  it('is not a change of the user’s', () => {
    const start = draft()
    expect(isInvestmentChanged({ ...start, currency: 'USD' }, start)).toBe(false)
    expect(isInvestmentChanged({ ...start, memo: 'x' }, start)).toBe(true)
  })
})
