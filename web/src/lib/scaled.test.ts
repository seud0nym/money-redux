import { formatPercentE6, formatScaled } from './scaled'

describe('formatScaled', () => {
  it('formats a scaled integer exactly, trimming trailing zeros', () => {
    expect(formatScaled(1_250_000_000, 8, 'en-US')).toBe('12.5')
    expect(formatScaled(1, 8, 'en-US')).toBe('0.00000001')
    expect(formatScaled(-150_000_000, 8, 'en-US')).toBe('-1.5')
  })

  it('keeps every digit of a large value, which a float would round', () => {
    expect(formatScaled('9007199254740993', 10, 'en-US', 2, 10)).toBe('900,719.9254740993')
    expect(formatScaled(9007199254740993n, 10, 'en-US', 2, 10)).toBe('900,719.9254740993')
  })

  it('shows at least the minimum decimals', () => {
    expect(formatScaled(80_000_000_000, 10, 'en-US', 2, 10)).toBe('8.00')
  })

  it('uses the locale’s separators', () => {
    expect(formatScaled(1_234_500_000_000, 8, 'de-DE')).toBe('12.345')
  })
})

describe('a number past 2^53 - 1, which may have lost digits', () => {
  it.each([Infinity, 2 ** 53])('is said to be more than the limit: %d', (n) => {
    expect(formatScaled(n, 2, 'en-US')).toBe('>90,071,992,547,409.91')
    expect(formatScaled(-n, 2, 'en-US')).toBe('<-90,071,992,547,409.91')
  })

  it('is exact up to the limit, and a dash when nothing is known', () => {
    expect(formatScaled(Number.MAX_SAFE_INTEGER, 2, 'en-US')).toBe('90,071,992,547,409.91')
    expect(formatScaled(NaN, 2, 'en-US')).toBe('\u2014')
  })
})

describe('formatPercentE6', () => {
  it('shows at most one decimal, or exactly those asked for', () => {
    expect(formatPercentE6(185_012, 'en-US')).toBe('18.5%')
    expect(formatPercentE6(200_000, 'en-US')).toBe('20%')
    expect(formatPercentE6(200_000, 'en-US', 2)).toBe('20.00%')
    expect(formatPercentE6(277, 'en-US', 2)).toBe('0.03%')
  })
})
