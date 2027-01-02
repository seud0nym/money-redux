import { addCents, formatMoney, intlLocale } from './money'

describe('formatMoney', () => {
  it('formats cents by locale and currency', () => {
    expect(formatMoney(123456, 'USD', 2, 'en-US')).toBe('$1,234.56')
    expect(formatMoney(123456, 'EUR', 2, 'de-DE').replace(/\s/g, ' ')).toBe('1.234,56 €')
  })

  it('uses the minor units it is given', () => {
    expect(formatMoney(1234, 'JPY', 0, 'en-US')).toBe('¥1,234')
    expect(formatMoney(1234, 'KWD', 3, 'en-US').replace(/\s/g, ' ')).toBe('KWD 1.234')
  })

  // Issue 210: the book's minor units are the scale, not the digits Intl reports for the currency.
  it('uses the minor units given where Intl reports others', () => {
    // Intl reports 0 digits for AFN and IQD; ISO 4217 and the book have 2 and 3.
    expect(formatMoney(150, 'AFN', 2, 'en-US').replace(/\s/g, ' ')).toBe('AFN 1.50')
    expect(formatMoney(1500, 'IQD', 3, 'en-US').replace(/\s/g, ' ')).toBe('IQD 1.500')
    // Intl reports 2 digits for BEF; ISO 4217 and the book have 0.
    expect(formatMoney(1500, 'BEF', 0, 'en-US').replace(/\s/g, ' ')).toBe('BEF 1,500')
  })

  it('keeps small and negative amounts exact', () => {
    expect(formatMoney(5, 'USD', 2, 'en-US')).toBe('$0.05')
    expect(formatMoney(-5, 'USD', 2, 'en-US')).toBe('-$0.05')
    expect(formatMoney(0, 'USD', 2, 'en-US')).toBe('$0.00')
  })

  it('does not lose precision beyond 2^53', () => {
    expect(formatMoney(9007199254740993n, 'USD', 2, 'en-US')).toBe('$90,071,992,547,409.93')
  })
})

describe('an amount that was not read exactly', () => {
  it('is shown as more than the limit, or less for a negative one', () => {
    expect(formatMoney(Infinity, 'USD', 2, 'en-US')).toBe('>$90,071,992,547,409.91')
    expect(formatMoney(-Infinity, 'USD', 2, 'en-US')).toBe('<-$90,071,992,547,409.91')
  })

  it('makes a sum with it one too, while other sums are exact at any size', () => {
    const most = Number.MAX_SAFE_INTEGER
    expect(addCents(most, 2)).toBe(9007199254740993n)
    expect(addCents(addCents(5n, Infinity), most)).toBe(Infinity)
    expect(addCents(0n, -Infinity)).toBe(-Infinity)
  })

  it('makes a sum unknown with an amount of the other sign, which may bring it below the limit', () => {
    expect(addCents(Infinity, -5)).toBeNaN()
    expect(addCents(5n, -Infinity)).toBeNaN()
    expect(addCents(Infinity, -Infinity)).toBeNaN()
    expect(addCents(addCents(Infinity, -5), 7)).toBeNaN()
  })
})

describe('intlLocale', () => {
  it('passes a real locale and rejects the pseudo-locale', () => {
    expect(intlLocale('en')).toBe('en')
    expect(intlLocale('pseudo')).toBeUndefined()
  })
})
