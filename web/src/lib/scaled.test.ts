import { formatScaled } from './scaled'

describe('formatScaled', () => {
  it('formats a scaled integer exactly, trimming trailing zeros', () => {
    expect(formatScaled(1_250_000_000, 8, 'en-US')).toBe('12.5')
    expect(formatScaled(1, 8, 'en-US')).toBe('0.00000001')
    expect(formatScaled(-150_000_000, 8, 'en-US')).toBe('-1.5')
  })

  it('keeps every digit of a large value, which a float would round', () => {
    expect(formatScaled(9007199254740993n, 10, 'en-US', 2, 10)).toBe('900,719.9254740993')
  })

  it('shows at least the minimum decimals', () => {
    expect(formatScaled(80_000_000_000, 10, 'en-US', 2, 10)).toBe('8.00')
  })

  it('uses the locale’s separators', () => {
    expect(formatScaled(1_234_500_000_000, 8, 'de-DE')).toBe('12.345')
  })
})
