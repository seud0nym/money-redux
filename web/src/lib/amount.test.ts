import {
  formatAmountInput,
  formatFigureInput,
  parseAmount,
  parseScaled,
  MAX_SCALED,
} from './amount'

describe('parseAmount: blank and invalid', () => {
  it.each(['', '   ', '-', '.', '+', '()', 'abc', '12abc', '$12.50', '1.2.3', '12..5', '1e3'])(
    'gives null for %j',
    (text) => {
      expect(parseAmount(text, 2, 'en-US')).toBeNull()
    },
  )
})

describe('parseAmount: en-US', () => {
  it('reads plain and grouped amounts as integer cents', () => {
    expect(parseAmount('12.50', 2, 'en-US')).toBe(1250)
    expect(parseAmount('1,234.56', 2, 'en-US')).toBe(123456)
    expect(parseAmount('1,234,567.89', 2, 'en-US')).toBe(123456789)
    expect(parseAmount('0.05', 2, 'en-US')).toBe(5)
    expect(parseAmount('7', 2, 'en-US')).toBe(700)
  })

  it('ignores surrounding whitespace', () => {
    expect(parseAmount('  12.50 \t', 2, 'en-US')).toBe(1250)
  })

  it('pads fewer fraction digits and refuses more', () => {
    expect(parseAmount('12.5', 2, 'en-US')).toBe(1250)
    expect(parseAmount('1.234', 2, 'en-US')).toBeNull()
    expect(parseAmount('1.005', 2, 'en-US')).toBeNull()
  })

  it('accepts a bare or leading decimal mark', () => {
    expect(parseAmount('12.', 2, 'en-US')).toBe(1200)
    expect(parseAmount('.5', 2, 'en-US')).toBe(50)
  })

  it('refuses a comma used as a decimal mark', () => {
    expect(parseAmount('12,50', 2, 'en-US')).toBeNull()
  })

  it('checks the group sizes: last group 3 digits, middle groups 2 or 3', () => {
    expect(parseAmount('1,23,456', 2, 'en-US')).toBe(12345600)
    expect(parseAmount('1,2345', 2, 'en-US')).toBeNull()
    expect(parseAmount('1,23', 2, 'en-US')).toBeNull()
    expect(parseAmount('1,2,345', 2, 'en-US')).toBeNull()
    expect(parseAmount(',123', 2, 'en-US')).toBeNull()
    expect(parseAmount('1,,234', 2, 'en-US')).toBeNull()
  })

  it('accepts spaces, no-break and narrow no-break spaces as group separators', () => {
    expect(parseAmount('1 234.56', 2, 'en-US')).toBe(123456)
    expect(parseAmount('1 234.56', 2, 'en-US')).toBe(123456)
    expect(parseAmount('1 234.56', 2, 'en-US')).toBe(123456)
  })

  it('reads the sign in each accepted form', () => {
    expect(parseAmount('-12.50', 2, 'en-US')).toBe(-1250)
    expect(parseAmount('−12.50', 2, 'en-US')).toBe(-1250)
    expect(parseAmount('12.50-', 2, 'en-US')).toBe(-1250)
    expect(parseAmount('(12.50)', 2, 'en-US')).toBe(-1250)
    expect(parseAmount('+12.50', 2, 'en-US')).toBe(1250)
  })

  it('refuses a sign given twice or in the middle', () => {
    expect(parseAmount('--5', 2, 'en-US')).toBeNull()
    expect(parseAmount('-5-', 2, 'en-US')).toBeNull()
    expect(parseAmount('1-2', 2, 'en-US')).toBeNull()
    expect(parseAmount('(-5)', 2, 'en-US')).toBeNull()
  })

  it('turns minus zero into plain zero', () => {
    expect(Object.is(parseAmount('-0', 2, 'en-US'), 0)).toBe(true)
    expect(Object.is(parseAmount('(0.00)', 2, 'en-US'), 0)).toBe(true)
  })

  it('refuses a result beyond the safe integer range and keeps the largest exact one', () => {
    expect(parseAmount('90071992547409.91', 2, 'en-US')).toBe(Number.MAX_SAFE_INTEGER)
    expect(parseAmount('90071992547409.92', 2, 'en-US')).toBeNull()
    expect(parseAmount('-90071992547409.92', 2, 'en-US')).toBeNull()
    expect(parseAmount('99999999999999999999', 2, 'en-US')).toBeNull()
  })

  it('refuses any fraction digit when the currency has none', () => {
    expect(parseAmount('1234', 0, 'en-US')).toBe(1234)
    expect(parseAmount('12.5', 0, 'en-US')).toBeNull()
    expect(parseAmount('12.0', 0, 'en-US')).toBeNull()
  })

  it('works with three fraction digits', () => {
    expect(parseAmount('1.5', 3, 'en-US')).toBe(1500)
    expect(parseAmount('1.2345', 3, 'en-US')).toBeNull()
  })
})

describe('an amount to edit that was not read exactly', () => {
  it.each([Infinity, -Infinity, NaN])('is text that cannot be saved unchanged: %d', (cents) => {
    const text = formatAmountInput(cents, 2, 'en-US')
    expect(text).not.toBe('')
    expect(parseAmount(text, 2, 'en-US')).toBeNull()
    expect(parseScaled(text, 2, 'en-US')).toBeNull()
  })
})

describe('parseScaled', () => {
  it('reads a quantity or price past 2^53 exactly, up to 64 bits', () => {
    expect(parseScaled('900,719.9254740993', 10, 'en-US')).toBe(9007199254740993n)
    expect(parseScaled('(900719.9254740993)', 10, 'en-US')).toBe(-9007199254740993n)
    expect(parseScaled('92233720368.54775807', 8, 'en-US')).toBe(MAX_SCALED)
    expect(parseScaled('92233720368.54775808', 8, 'en-US')).toBeNull()
  })

  it('refuses what parseAmount does', () => {
    expect(parseScaled('', 8, 'en-US')).toBeNull()
    expect(parseScaled('0.123456789', 8, 'en-US')).toBeNull()
  })
})

describe('parseAmount: other locales', () => {
  it('reads de-DE with the comma as the only decimal mark', () => {
    expect(parseAmount('1.234,56', 2, 'de-DE')).toBe(123456)
    expect(parseAmount('12,5', 2, 'de-DE')).toBe(1250)
    expect(parseAmount('12.50', 2, 'de-DE')).toBeNull()
  })

  it.each([' ', ' ', ' '])('reads fr-FR grouped with %j', (space) => {
    expect(parseAmount(`1${space}234,56`, 2, 'fr-FR')).toBe(123456)
  })

  it('refuses a full stop as a decimal mark in fr-FR', () => {
    expect(parseAmount('12.50', 2, 'fr-FR')).toBeNull()
  })

  it('reads ja-JP yen without fraction digits', () => {
    expect(parseAmount('1,234', 0, 'ja-JP')).toBe(1234)
  })
})

describe('formatAmountInput', () => {
  it('writes a plain editable number with the locale decimal mark', () => {
    expect(formatAmountInput(123456, 2, 'en-US')).toBe('1234.56')
    expect(formatAmountInput(123456, 2, 'de-DE')).toBe('1234,56')
    expect(formatAmountInput(1234, 0, 'ja-JP')).toBe('1234')
  })

  it('always writes exactly the currency fraction digits', () => {
    expect(formatAmountInput(1200, 2, 'en-US')).toBe('12.00')
    expect(formatAmountInput(0, 2, 'en-US')).toBe('0.00')
    expect(formatAmountInput(1500, 3, 'en-US')).toBe('1.500')
  })

  it('writes a negative with a leading ASCII hyphen-minus and a zero integer part', () => {
    expect(formatAmountInput(-5, 2, 'en-US')).toBe('-0.05')
    expect(formatAmountInput(-123456, 2, 'de-DE')).toBe('-1234,56')
    expect(formatAmountInput(-5, 2, 'sv-SE')).toBe('-0,05')
  })

  it('has no grouping and no currency symbol on a large amount', () => {
    expect(formatAmountInput(123456789012, 2, 'en-US')).toBe('1234567890.12')
  })

  it.each(['en-US', 'de-DE', 'fr-FR', 'sv-SE'])(
    'round-trips through parseAmount in %s',
    (locale) => {
      for (const cents of [0, 5, -5, 100, 123456, -123456, 99999999999]) {
        expect(parseAmount(formatAmountInput(cents, 2, locale), 2, locale)).toBe(cents)
      }
      expect(parseAmount(formatAmountInput(1234, 0, locale), 0, locale)).toBe(1234)
    },
  )
})

describe('formatFigureInput', () => {
  it.each([
    [3_500_000_000, 8, 0, '35'],
    [150_000_000, 8, 0, '1.5'],
    [1, 8, 0, '0.00000001'],
    [0, 8, 0, '0'],
    [1_000_000_000_000, 10, 2, '100.00'],
    [333_333_333_333, 10, 2, '33.3333333333'],
    [12_500_000_000, 10, 2, '1.25'],
    [1250, 2, 2, '12.50'],
    [100, 0, 0, '100'],
  ])('writes %d at scale %d with at least %d decimals as %s', (value, scale, least, text) => {
    expect(formatFigureInput(value, scale, least, 'en-US')).toBe(text)
    expect(parseAmount(text, scale, 'en-US')).toBe(value)
  })

  it('uses the locale’s decimal separator', () => {
    expect(formatFigureInput(150_000_000, 8, 0, 'de-DE')).toBe('1,5')
    expect(formatFigureInput(3_500_000_000, 8, 0, 'de-DE')).toBe('35')
  })
})
