import { formatMoney, intlLocale } from './money'

describe('formatMoney', () => {
  it('formats cents by locale and currency', () => {
    expect(formatMoney(123456, 'USD', 'en-US')).toBe('$1,234.56')
    expect(formatMoney(123456, 'EUR', 'de-DE').replace(/\s/g, ' ')).toBe('1.234,56 €')
  })

  it('uses the currency minor unit', () => {
    expect(formatMoney(1234, 'JPY', 'en-US')).toBe('¥1,234')
  })

  it('keeps small and negative amounts exact', () => {
    expect(formatMoney(5, 'USD', 'en-US')).toBe('$0.05')
    expect(formatMoney(-5, 'USD', 'en-US')).toBe('-$0.05')
    expect(formatMoney(0, 'USD', 'en-US')).toBe('$0.00')
  })

  it('does not lose precision beyond 2^53', () => {
    expect(formatMoney(9007199254740993n, 'USD', 'en-US')).toBe('$90,071,992,547,409.93')
  })
})

describe('intlLocale', () => {
  it('passes a real locale and rejects the pseudo-locale', () => {
    expect(intlLocale('en')).toBe('en')
    expect(intlLocale('pseudo')).toBeUndefined()
  })
})
