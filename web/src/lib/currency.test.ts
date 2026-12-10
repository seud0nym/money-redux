import { formatAmountInput, parseAmount } from './amount'
import { UnknownCurrencyError, minorUnitsLookup } from './currency'
import { formatMoney } from './money'

// Issue 210. Synthetic list: AFN, IQD and BEF are currencies whose ISO 4217 minor units (the
// book's scale) differ from the digits Intl reports for them (0, 0 and 2).
const units = minorUnitsLookup([
  { code: 'USD', minorUnits: 2 },
  { code: 'JPY', minorUnits: 0 },
  { code: 'AFN', minorUnits: 2 },
  { code: 'IQD', minorUnits: 3 },
  { code: 'BEF', minorUnits: 0 },
])

describe('minorUnitsLookup', () => {
  it("gives the book's minor units, not Intl's digits", () => {
    expect(units('USD')).toBe(2)
    expect(units('JPY')).toBe(0)
    expect(units('AFN')).toBe(2)
    expect(units('IQD')).toBe(3)
    expect(units('BEF')).toBe(0)
  })

  it('fails loudly on a currency the book does not have, rather than guess a scale', () => {
    expect(() => units('XTS')).toThrow(UnknownCurrencyError)
    expect(() => units('')).toThrow(UnknownCurrencyError)
  })
})

describe('amounts in a currency whose two scales differ', () => {
  it('reads typed AFN in hundredths, as the server stores it', () => {
    expect(parseAmount('1.50', units('AFN'), 'en-US')).toBe(150)
    expect(parseAmount('1', units('AFN'), 'en-US')).toBe(100)
  })

  it('reads typed IQD in thousandths', () => {
    expect(parseAmount('2.5', units('IQD'), 'en-US')).toBe(2500)
  })

  it('reads typed BEF as whole francs and refuses decimals', () => {
    expect(parseAmount('1500', units('BEF'), 'en-US')).toBe(1500)
    expect(parseAmount('15.00', units('BEF'), 'en-US')).toBeNull()
  })

  it('round-trips stored amounts through the entry text unchanged', () => {
    for (const [cents, code] of [
      [150, 'AFN'],
      [-2500, 'IQD'],
      [1500, 'BEF'],
    ] as const) {
      const text = formatAmountInput(cents, units(code), 'en-US')
      expect(parseAmount(text, units(code), 'en-US')).toBe(cents)
    }
  })

  it('shows stored amounts at the same scale', () => {
    expect(formatMoney(150, 'AFN', units('AFN'), 'en-US').replace(/\s/g, ' ')).toBe('AFN 1.50')
    expect(formatMoney(2500, 'IQD', units('IQD'), 'en-US').replace(/\s/g, ' ')).toBe('IQD 2.500')
  })
})
